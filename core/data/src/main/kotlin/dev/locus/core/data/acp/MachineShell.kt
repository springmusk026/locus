package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.mcp.LocalLaunch
import dev.locus.core.remote.SshService
import dev.locus.core.model.SshHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshSession
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue

/**
 * The shell lines Locus runs of its own on an SSH machine for an agent: its state, its install, its sign-in
 * (docs/design/external-agents.md, "Where an agent runs").
 */
internal object MachineShell {
    /**
     * Where the vendors' own installers put their programs (OpenCode: ~/.opencode/bin; Kiro, Antigravity: ~/.local/bin),
     * at the end of PATH, so a program the user has elsewhere still comes first. Valid in sh and in fish.
     */
    const val AGENT_PATH = "export PATH=\"\$PATH:\$HOME/.local/bin:\$HOME/.opencode/bin\""

    /**
     * The command line that runs POSIX sh [script] through the user's login shell, whatever shell that is, with stdin left
     * to the script. It first says which process runs it ([RemoteAgentScripts.ANNOUNCE]). The script goes as base64: no
     * quote or backslash of it passes through the login shell.
     */
    fun run(script: String): String {
        val encoded = Base64.getEncoder().encodeToString("$AGENT_PATH\n$script".toByteArray())
        val inner = "sh -c ${LocalLaunch.shellQuote(RemoteAgentScripts.ANNOUNCE)}; exec sh -c 'eval \"\$(echo $encoded | base64 -d)\"'"
        return "exec \"\${SHELL:-/bin/sh}\" -lc ${LocalLaunch.shellQuote(inner)}"
    }

    /** Runs [check] with its output dropped and nothing to read; its exit code, or null when the machine didn't say in time. */
    suspend fun exitCode(ssh: SshService, client: SshClient, host: SshHost, check: String, timeoutMs: Long): Int? {
        val out = ssh.execOn(client, host, run("( $check\n) </dev/null >/dev/null 2>&1\necho \"$EXIT_MARK\$?\""), timeoutMs, MAX_CHARS)
        return exitIn(out)
    }

    /** [exitCode] of [check], and then the line [ask] prints, over the same connection. */
    suspend fun exitCodeAnd(ssh: SshService, client: SshClient, host: SshHost, check: String, ask: String, timeoutMs: Long): Pair<Int?, String> {
        val script = "( $check\n) </dev/null >/dev/null 2>&1\necho \"$EXIT_MARK\$?\"\necho \"$SAID_MARK\$( $ask )\""
        val out = ssh.execOn(client, host, run(script), timeoutMs, MAX_CHARS)
        return exitIn(out) to out.substringAfterLast(SAID_MARK, "").substringBefore('\n').trim()
    }

    private fun exitIn(out: String) = out.substringAfterLast(EXIT_MARK, "").trim().substringBefore('\n').trim().toIntOrNull()

    private const val EXIT_MARK = "@@locus-exit "
    private const val SAID_MARK = "@@locus-said "
    private const val MAX_CHARS = 4_000
}

/**
 * [SshService.withClient] for several commands one after another. sshlib disconnects when a connection's last channel
 * closes, so one idle session stays open until [block] is done.
 */
internal suspend fun <T> SshService.withOpenClient(hostId: String, block: suspend (SshClient, SshHost) -> T): T = withClient(hostId) { client, host ->
    val idle = client.openSession()
    try {
        block(client, host)
    } finally {
        runCatching { idle?.close() }
    }
}

/** A stream another coroutine fills chunk by chunk: a read waits for the next one, and ends once [finish]ed or closed. */
internal class ChunkStream : InputStream() {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    private var current = ByteArray(0)
    private var at = 0

    fun put(bytes: ByteArray) {
        if (bytes.isNotEmpty()) chunks.put(bytes)
    }

    fun finish() = chunks.put(END)

    override fun close() = finish()

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int = when {
        len == 0 -> 0
        at >= current.size && !next() -> -1
        else -> minOf(len, current.size - at).also { n ->
            current.copyInto(b, off, at, at + n)
            at += n
        }
    }

    /** Waits for the next chunk; false at the end, which is left in place so every later read ends too. */
    private fun next(): Boolean {
        val chunk = chunks.take()
        if (chunk === END) return false.also { chunks.put(END) }
        current = chunk
        at = 0
        return true
    }

    private companion object {
        val END = ByteArray(0)
        const val BYTE = 0xff
    }
}

/**
 * Takes the line that says which process runs the program ([RemoteProgram.MARK]) out of its output, with what the login
 * shell's own start-up files printed before it. A program that never got to say it keeps its whole output: it's the error.
 */
internal class AnnouncedOutput(private val out: ChunkStream) {
    private val held = ByteArrayOutputStream()
    private var announced = false

    /** The program once it said who it is; null when its output ended without that, or what it said isn't a program. */
    val program = CompletableDeferred<RemoteProgram?>()

    fun feed(chunk: ByteArray) {
        if (announced) return out.put(chunk)
        held.write(chunk)
        val text = String(held.toByteArray(), Charsets.ISO_8859_1)
        val mark = text.indexOf(RemoteProgram.MARK)
        val end = if (mark < 0) -1 else text.indexOf('\n', mark)
        if (end < 0) return
        announced = true
        program.complete(RemoteProgram.parse(text.substring(mark, end).trimEnd('\r')))
        out.put(text.substring(end + 1).toByteArray(Charsets.ISO_8859_1))
        held.reset()
    }

    /** The end of the output; [errors]: what came on stderr, shown only when the program never started. */
    fun end(errors: ByteArray) {
        if (!announced) {
            out.put(held.toByteArray())
            out.put(errors)
        }
        program.complete(null)
        out.finish()
    }
}

/**
 * An installer or a sign-in on a machine: a session of its own on an open connection, its command started with [begin].
 * With [stop] it ends with everything it started, by its pid and start time ([RemoteAgentScripts.stop]): closing the
 * session alone would leave it running there. Whoever [open]s one must [stop] it, also when [begin] was cancelled or
 * failed: the machine may have started the command all the same.
 */
internal class MachineProgram private constructor(
    private val ssh: SshService,
    private val client: SshClient,
    private val host: SshHost,
    private val session: SshSession,
    private val announceMs: Long,
) {
    private val stream = ChunkStream()
    private val announced = AnnouncedOutput(stream)

    /** The machine was asked to run the command, and didn't refuse. */
    @Volatile private var asked = false

    /** What the first [stop] found. */
    @Volatile private var stopped: Boolean? = null

    /** What it prints, stdout and stderr together. */
    val output: InputStream get() = stream

    /** Not a child of the caller's: a Cancel mustn't end it before the line that says what to stop was read. [stop] ends it. */
    private val reader: Job = CoroutineScope(Dispatchers.IO).launch {
        val errors = ByteArrayOutputStream()
        val err = launch { runCatching { for (chunk in session.stderr) if (errors.size() < MAX_ERRORS) errors.write(chunk) } }
        runCatching { for (chunk in session.stdout) announced.feed(chunk) }
        err.join()
        announced.end(errors.toByteArray())
    }

    /** Runs [script]; [tty]: in a terminal of its own, wide enough that no link is wrapped. */
    suspend fun begin(script: String, tty: Boolean) {
        val ready = !tty || session.requestPty("xterm", AgentLogin.TTY_COLUMNS, AgentLogin.TTY_ROWS, 0, 0)
        // Cancelled by now: nothing was asked, so there's nothing to look for.
        currentCoroutineContext().ensureActive()
        asked = ready
        if (ready) asked = session.requestExec(MachineShell.run(script))
        if (!asked) throw ToolException("${host.alias} refused to run the command.")
    }

    suspend fun write(text: String) = session.write(text.toByteArray(Charsets.UTF_8))

    /** Its exit code once it ended, null while it runs. Throws when the connection dropped: how it ended isn't known then. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun exitCode(): Int? = when {
        session.exitInfo.isCompleted -> when (val e = runCatching { session.exitInfo.getCompleted() }.getOrNull()) {
            is SessionExit.Status -> e.code.toInt()
            is SessionExit.Signal -> SIGNALLED
            null -> throw dropped()
        }
        !session.isOpen -> throw dropped()
        else -> null
    }

    private fun dropped() = ToolException("The connection to ${host.alias} dropped. What was running there may still be.")

    /** Stops it if it still runs. False when the machine didn't confirm that nothing of it is left. A second call only says that again. */
    suspend fun stop(): Boolean = stopped ?: run {
        val gone = !asked || exited() || halted()
        stopped = gone
        runCatching { session.close() }
        reader.cancel()
        stream.finish()
        gone
    }

    private fun exited() = runCatching { exitCode() != null }.getOrDefault(false)

    /**
     * Stops it by the pid it announced. It may have only just started, its announcement still on the way or its login shell
     * still starting: without waiting for that it would go on running with nobody knowing.
     */
    private suspend fun halted(): Boolean {
        val program = withTimeoutOrNull(announceMs) { announced.program.await() }?.takeIf { it.valid } ?: return exited()
        return runCatching {
            val said = ssh.execOn(client, host, RemoteAgentScripts.stop(program), STOP_TIMEOUT_MS)
            RemoteAgentScripts.STOPPED in said || RemoteAgentScripts.GONE in said
        }.getOrDefault(false)
    }

    companion object {
        private const val STOP_TIMEOUT_MS = 20_000L

        /** How long [stop] waits to hear which program to stop: a login shell with slow start-up files takes seconds. */
        const val ANNOUNCE_TIMEOUT_MS = 10_000L
        private const val MAX_ERRORS = 8_000

        /** The exit code of a program a signal ended, as a shell gives it for one without a number. */
        private const val SIGNALLED = 128

        /** A session on [client] for one program; nothing runs yet. */
        suspend fun open(ssh: SshService, client: SshClient, host: SshHost, announceMs: Long = ANNOUNCE_TIMEOUT_MS): MachineProgram =
            MachineProgram(ssh, client, host, client.openSession() ?: throw ToolException("Couldn't open a session on ${host.alias}."), announceMs)
    }
}
