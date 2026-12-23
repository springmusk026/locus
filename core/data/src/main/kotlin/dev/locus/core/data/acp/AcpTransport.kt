package dev.locus.core.data.acp

import dev.locus.core.data.mcp.StdioProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** How an agent's connection ended (docs/design/external-agents.md, "States"). */
sealed interface AcpEnd {
    /** The program exited by itself with [code] (128 + n when a signal ended it under a shell). */
    data class Exited(val code: Int) : AcpEnd

    /** A signal ended it ([name] as the SSH server reports it, e.g. "KILL"). */
    data class Signalled(val name: String) : AcpEnd

    /** The SSH connection dropped; the agent on the machine ends with it. */
    data class Disconnected(val reason: String?) : AcpEnd

    /** Locus stopped it (Stop, the chat closed, Reconnect). */
    data object Stopped : AcpEnd
}

/**
 * One agent's standard streams, line by line: the ACP stdio transport ("Messages are delimited by
 * newlines (\n), and MUST NOT contain embedded newlines", agentclientprotocol.com/protocol/v1/transports).
 * stderr is the agent's log: it is drained and only its end is kept, for errors.
 */
interface AcpTransport {
    /** The next line from the agent's stdout without its line break, or null once the stream ended. */
    suspend fun readLine(): String?

    suspend fun writeLine(line: String)

    /** Ends the agent: closes its input, waits briefly, then forces it. Safe to call more than once. */
    suspend fun close()

    /** The end of what the agent wrote to stderr. */
    fun stderrTail(): String

    /** Returns once stderr has ended and all of it is in [stderrTail] (a program's last words come after its stdout closed). */
    suspend fun awaitStderr() = Unit

    /** How it ended, once it has; null while it runs. */
    fun ended(): AcpEnd?

    /** The agent's program on an SSH machine as it announced itself ([RemoteProgram]); null elsewhere, or before it did. */
    val program: RemoteProgram? get() = null

    /** Whether the connection still answers (a round trip to the SSH machine); a local program has nothing to ask. */
    suspend fun alive(): Boolean = true

    /** Cuts a connection that stopped answering ([ExternalLinkWatch]): it ends at once, as [AcpEnd.Disconnected] with [reason]. */
    suspend fun drop(reason: String) = Unit

    /** Set when the agent outlives its connection ([KeptTransport]). */
    val kept: KeptLink? get() = null

    /** The turn that runs is the one request [id] asked for; null: none runs. */
    fun turn(id: Long?) = Unit

    /** The agent's request [key] came as [line] and waits for its [answer]. */
    fun asked(key: String, line: String) = Unit

    /** Writes [line], the answer to the agent's request [key]. */
    suspend fun answer(key: String, line: String) = writeLine(line)
}

/**
 * Splits a byte stream into UTF-8 lines. A line longer than [maxBytes] is dropped (counted in
 * [dropped]) rather than kept growing: an agent must not be able to fill Locus's memory with one line.
 */
internal class LineAssembler(private val maxBytes: Int = MAX_LINE_BYTES) {
    private val buffer = ByteArrayOutputStream()
    private var overflow = false
    var dropped = 0
        private set

    /** How many bytes fed so far are whole lines, their line breaks included; right for the line being emitted. */
    var consumed = 0L
        private set
    private var fed = 0L

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size, emit: (String) -> Unit) {
        var start = offset
        val end = offset + length
        for (i in offset until end) {
            if (bytes[i] != NEWLINE) continue
            append(bytes, start, i - start)
            consumed = fed + (i - offset) + 1
            finishLine(emit)
            start = i + 1
        }
        if (start < end) append(bytes, start, end - start)
        fed += length
    }

    /** The last line when the stream ends without a final line break. */
    fun finish(emit: (String) -> Unit) {
        if (buffer.size() > 0 || overflow) finishLine(emit)
    }

    private fun append(bytes: ByteArray, offset: Int, length: Int) {
        if (overflow || length == 0) return
        if (buffer.size() + length > maxBytes) {
            overflow = true
            buffer.reset()
            return
        }
        buffer.write(bytes, offset, length)
    }

    private fun finishLine(emit: (String) -> Unit) {
        if (overflow) {
            dropped++
        } else {
            emit(buffer.toString(Charsets.UTF_8.name()).removeSuffix("\r"))
        }
        buffer.reset()
        overflow = false
    }

    companion object {
        private const val NEWLINE = '\n'.code.toByte()

        /** Far above any real ACP message (a whole file in fs/write_text_file is the largest). */
        const val MAX_LINE_BYTES = 16 * 1024 * 1024
    }
}

/** Keeps the end of a stream of text (an agent's stderr), scrubbed when read. */
internal class TextTail(private val max: Int = 4_000) {
    private val buffer = StringBuilder()

    @Synchronized
    fun append(s: String) {
        buffer.append(s)
        if (buffer.length > max) buffer.delete(0, buffer.length - max)
    }

    @Synchronized
    fun clear() = buffer.setLength(0)

    @Synchronized
    fun text(): String = buffer.toString().trim()
}

/**
 * The agent's stdout lines waiting for the reader: at most [QUEUED_LINES], so the pump waits (a suspending [put])
 * instead of queueing an agent's flood in memory. After [stop] nobody reads them: a waiting pump is woken and every
 * later line is dropped, so the pump still reads the agent's output to its end. A pump that stopped reading would
 * leave a local agent blocked on a full pipe as it writes its last words (and force-killed), and lose an SSH
 * agent's last lines.
 */
internal class LineQueue<T : Any> {
    private val lines = Channel<T>(QUEUED_LINES)

    @Volatile private var stopped = false

    suspend fun put(line: T) {
        if (stopped) return
        try {
            lines.send(line)
        } catch (e: CancellationException) {
            // [stop] cancelled the queue under a waiting send: the line is dropped. The pump's own cancellation still ends it.
            currentCoroutineContext().ensureActive()
            if (!stopped) throw e
        }
    }

    /** The stream ended: the reader gets what's queued, then null. */
    fun end() {
        lines.close()
    }

    suspend fun take(): T? = lines.receiveCatching().getOrNull()

    fun stop() {
        stopped = true
        lines.cancel()
    }

    companion object {
        /** Lines waiting for the reader at most, each up to [LineAssembler.MAX_LINE_BYTES]; the agent's pipe (or the SSH channel) waits beyond that. */
        const val QUEUED_LINES = 64
    }
}

/**
 * An agent started as a local program (in Locus's Linux, or a fake in tests): its stdout read line by
 * line on the IO dispatcher, stderr drained into a tail.
 */
class StreamTransport(
    private val process: StdioProcess,
    scope: CoroutineScope,
) : AcpTransport {
    private val lines = LineQueue<String>()
    private val tail = TextTail()
    private val writeLock = Mutex()
    private val writer: OutputStream = process.stdin

    @Volatile private var stopped = false

    private val stderrJob: Job

    init {
        scope.launch(Dispatchers.IO) { pump(process.stdout) }
        stderrJob = scope.launch(Dispatchers.IO) {
            runCatching {
                process.stderr.use { input ->
                    val chunk = ByteArray(4_096)
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        tail.append(String(chunk, 0, n, Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private suspend fun pump(input: InputStream) {
        val assembler = LineAssembler()
        val chunk = ByteArray(64 * 1024)
        // The lines of one read, handed on with a suspending send (the feed itself can't suspend).
        val read = ArrayList<String>()
        try {
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                assembler.feed(chunk, 0, n) { read += it }
                sendAll(read)
            }
            assembler.finish { read += it }
            sendAll(read)
        } catch (_: java.io.IOException) {
            // The stream closed under us (the process was stopped): the end of the lines.
        } finally {
            lines.end()
        }
    }

    private suspend fun sendAll(read: MutableList<String>) {
        for (line in read) lines.put(line)
        read.clear()
    }

    override suspend fun readLine(): String? = lines.take()

    override suspend fun writeLine(line: String) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            writer.write((line + "\n").toByteArray(Charsets.UTF_8))
            writer.flush()
        }
    }

    override suspend fun close() {
        if (stopped) return
        stopped = true
        // Nobody reads the lines any more: the pump drops them and reads on to the end ([LineQueue]).
        lines.stop()
        runCatching { process.stop() }
    }

    override fun stderrTail(): String = tail.text()

    override suspend fun awaitStderr() = stderrJob.join()

    override fun ended(): AcpEnd? = when {
        process.isAlive -> null
        stopped -> AcpEnd.Stopped
        else -> AcpEnd.Exited(process.exitCode ?: -1)
    }

    companion object {
        /** Lines waiting for the reader at most ([LineQueue]). */
        const val QUEUED_LINES = LineQueue.QUEUED_LINES
    }
}

/**
 * An agent on one of the user's machines: an SSH exec channel whose stdin and stdout are the ACP
 * stdio ([dev.locus.core.data.ssh.SshService.withClient] keeps the connection open around it). Built
 * from plain functions so tests need no SSH server. The first line that announces the agent's program
 * ([RemoteProgram.MARK]) is taken out of the stream and kept as [program].
 */
class ChannelTransport(
    private val stdout: ReceiveChannel<ByteArray>,
    stderr: ReceiveChannel<ByteArray>,
    private val write: suspend (ByteArray) -> Unit,
    private val stop: suspend () -> Unit,
    private val exit: () -> AcpEnd?,
    scope: CoroutineScope,
    /** A round trip to the machine ([alive]): true when it answered. */
    private val ping: suspend () -> Boolean = { true },
    /** Lets the connection go without waiting for it ([drop]). */
    private val cut: suspend () -> Unit = {},
) : AcpTransport {
    // Bounded ([LineQueue]): a full queue stops taking the channel's chunks until the reader catches up.
    private val lines = LineQueue<String>()
    private val tail = TextTail()
    private val writeLock = Mutex()

    @Volatile private var stopped = false

    /** Why [drop] cut the connection; null while it wasn't. */
    @Volatile private var dropped: String? = null

    @Volatile private var announced = false

    @Volatile override var program: RemoteProgram? = null
        private set

    /** Whether [line] is the program's announcement (taken out of the stream): only the first such line is. */
    private fun announcement(line: String): Boolean {
        if (announced || !line.startsWith(RemoteProgram.MARK)) return false
        announced = true
        program = RemoteProgram.parse(line)
        return true
    }

    init {
        scope.launch {
            val assembler = LineAssembler()
            val read = ArrayList<String>()
            try {
                for (chunk in stdout) {
                    assembler.feed(chunk) { read += it }
                    for (line in read) if (!announcement(line)) lines.put(line)
                    read.clear()
                }
                assembler.finish { read += it }
                for (line in read) if (!announcement(line)) lines.put(line)
            } catch (_: Exception) {
                // The channel failed with the connection: the end of the lines.
            } finally {
                lines.end()
            }
        }
    }

    private val stderrJob: Job = scope.launch {
        runCatching { for (chunk in stderr) tail.append(String(chunk, Charsets.UTF_8)) }
    }

    // A connection that was cut may never end its stderr: what came is all there is.
    override suspend fun awaitStderr() {
        if (dropped == null) stderrJob.join()
    }

    override suspend fun readLine(): String? = lines.take()

    override suspend fun writeLine(line: String) = writeLock.withLock { write((line + "\n").toByteArray(Charsets.UTF_8)) }

    override suspend fun alive(): Boolean = try {
        ping()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    override suspend fun drop(reason: String) {
        if (stopped || dropped != null) return
        dropped = reason
        // The reader gets its end now, not when the dead connection finally gives up.
        lines.stop()
        runCatching { cut() }
    }

    override suspend fun close() {
        if (stopped) return
        stopped = true
        lines.stop()
        runCatching { stop() }
    }

    override fun stderrTail(): String = tail.text()

    override fun ended(): AcpEnd? = when {
        stopped -> AcpEnd.Stopped
        dropped != null -> AcpEnd.Disconnected(dropped)
        else -> exit()
    }
}
