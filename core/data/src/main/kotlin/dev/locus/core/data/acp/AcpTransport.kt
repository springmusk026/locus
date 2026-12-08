package dev.locus.core.data.acp

import dev.locus.core.data.mcp.StdioProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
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

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size, emit: (String) -> Unit) {
        var start = offset
        val end = offset + length
        for (i in offset until end) {
            if (bytes[i] != NEWLINE) continue
            append(bytes, start, i - start)
            finishLine(emit)
            start = i + 1
        }
        if (start < end) append(bytes, start, end - start)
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
    fun text(): String = buffer.toString().trim()
}

/**
 * An agent started as a local program (in Locus's Linux, or a fake in tests): its stdout read line by
 * line on the IO dispatcher, stderr drained into a tail.
 */
class StreamTransport(
    private val process: StdioProcess,
    scope: CoroutineScope,
) : AcpTransport {
    private val lines = Channel<String>(Channel.UNLIMITED)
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

    private fun pump(input: InputStream) {
        val assembler = LineAssembler()
        val chunk = ByteArray(64 * 1024)
        try {
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                assembler.feed(chunk, 0, n) { lines.trySend(it) }
            }
            assembler.finish { lines.trySend(it) }
        } catch (_: java.io.IOException) {
            // The stream closed under us (the process was stopped): the end of the lines.
        } finally {
            lines.close()
        }
    }

    override suspend fun readLine(): String? = lines.receiveCatching().getOrNull()

    override suspend fun writeLine(line: String) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            writer.write((line + "\n").toByteArray(Charsets.UTF_8))
            writer.flush()
        }
    }

    override suspend fun close() {
        if (stopped) return
        stopped = true
        runCatching { process.stop() }
    }

    override fun stderrTail(): String = tail.text()

    override suspend fun awaitStderr() = stderrJob.join()

    override fun ended(): AcpEnd? = when {
        process.isAlive -> null
        stopped -> AcpEnd.Stopped
        else -> AcpEnd.Exited(process.exitCode ?: -1)
    }
}

/**
 * An agent on one of the user's machines: an SSH exec channel whose stdin and stdout are the ACP
 * stdio ([dev.locus.core.data.ssh.SshService.withClient] keeps the connection open around it). Built
 * from plain functions so tests need no SSH server.
 */
class ChannelTransport(
    private val stdout: ReceiveChannel<ByteArray>,
    stderr: ReceiveChannel<ByteArray>,
    private val write: suspend (ByteArray) -> Unit,
    private val stop: suspend () -> Unit,
    private val exit: () -> AcpEnd?,
    scope: CoroutineScope,
) : AcpTransport {
    private val lines = Channel<String>(Channel.UNLIMITED)
    private val tail = TextTail()
    private val writeLock = Mutex()

    @Volatile private var stopped = false

    init {
        scope.launch {
            val assembler = LineAssembler()
            try {
                for (chunk in stdout) assembler.feed(chunk) { lines.trySend(it) }
                assembler.finish { lines.trySend(it) }
            } catch (_: Exception) {
                // The channel failed with the connection: the end of the lines.
            } finally {
                lines.close()
            }
        }
    }

    private val stderrJob: Job = scope.launch {
        runCatching { for (chunk in stderr) tail.append(String(chunk, Charsets.UTF_8)) }
    }

    override suspend fun awaitStderr() = stderrJob.join()

    override suspend fun readLine(): String? = lines.receiveCatching().getOrNull()

    override suspend fun writeLine(line: String) = writeLock.withLock { write((line + "\n").toByteArray(Charsets.UTF_8)) }

    override suspend fun close() {
        if (stopped) return
        stopped = true
        runCatching { stop() }
    }

    override fun stderrTail(): String = tail.text()

    override fun ended(): AcpEnd? = if (stopped) AcpEnd.Stopped else exit()
}
