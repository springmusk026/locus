package dev.locus.core.data.acp

import dev.locus.core.data.acp.AcpConnection.Companion.arr
import dev.locus.core.data.acp.AcpConnection.Companion.long
import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** CreateTerminalRequest: what to run, where, with which variables, and how much output to keep. */
data class AcpTerminalRequest(
    val command: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val cwd: String? = null,
    val outputByteLimit: Long? = null,
) {
    /**
     * The line `/bin/sh -c` runs: [command] alone when there are no [args] (agents send a whole shell line
     * that way), else the program and its arguments, each quoted.
     */
    fun commandLine(): String = if (args.isEmpty()) command else (listOf(command) + args).joinToString(" ") { quote(it) }

    companion object {
        /** A variable name Locus passes on; others are dropped. */
        private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")
        private const val MAX_ENV = 64

        fun parse(params: JsonObject): AcpTerminalRequest? {
            val command = params["command"].str()?.takeIf { it.isNotBlank() } ?: return null
            val env = params["env"].arr().mapNotNull { e ->
                val o = e.obj() ?: return@mapNotNull null
                val name = o["name"].str()?.takeIf { NAME.matches(it) } ?: return@mapNotNull null
                name to (o["value"].str() ?: return@mapNotNull null)
            }.take(MAX_ENV).toMap()
            return AcpTerminalRequest(
                command = command,
                args = params["args"].arr().mapNotNull { it.str() },
                env = env,
                cwd = params["cwd"].str()?.takeIf { it.isNotBlank() },
                outputByteLimit = params["outputByteLimit"].long()?.takeIf { it >= 0 },
            )
        }

        private fun quote(s: String) = if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "-_./=:@%+," }) s else "'" + s.replace("'", "'\\''") + "'"
    }
}

/** TerminalExitStatus: the exit code, or the signal that ended it (null both while it runs). */
data class AcpTerminalExit(val exitCode: Int?, val signal: String?) {
    fun toJson(): JsonObject = buildJsonObject {
        put("exitCode", exitCode)
        put("signal", signal)
    }
}

/** TerminalOutputResponse. */
data class AcpTerminalOutput(val output: String, val truncated: Boolean, val exit: AcpTerminalExit?) {
    fun toJson(): JsonObject = buildJsonObject {
        put("output", output)
        put("truncated", truncated)
        exit?.let { put("exitStatus", it.toJson()) }
    }
}

/** A terminal as the chat shows it inside its tool call: the command, its output so far, and how it ended. */
data class ExternalTerminalView(
    val id: String,
    val command: String,
    val output: String,
    val truncated: Boolean,
    val exit: AcpTerminalExit?,
    /** Locus stopped it: the user's Stop, or it ran past [ExternalTerminals.maxRuntime]. */
    val stoppedByLocus: Boolean = false,
) {
    val running: Boolean get() = exit == null
}

/** A command started for a terminal: its merged output, its end, and a way to stop it. */
interface TerminalProcess {
    /** Reads what it prints (stdout and stderr) until it closes, handing each piece to [onText]. */
    suspend fun pump(onText: (String) -> Unit)

    /** Its exit code once it ends. */
    suspend fun awaitExit(): Int

    /** Stops it (and what it started). */
    suspend fun kill()
}

/** Starts [commandLine] with `/bin/sh -c` in [cwd] with [env] added: in Locus's Linux, or a fake in tests. */
fun interface TerminalStarter {
    suspend fun start(commandLine: String, cwd: String, env: Map<String, String>): TerminalProcess
}

/**
 * The ACP terminal methods for one session of an agent on the phone (docs/design/external-agents.md,
 * "Terminals"): commands run in Locus's Linux in the session's folder [root] (or a folder inside it),
 * never outside it. The project's "before a command" rules apply as they do to Locus's own commands
 * ([blockReason]). Output is kept up to the agent's `outputByteLimit`, at most [maxBytes], cut from the
 * start at a character boundary as the spec asks; a command still running after [maxRuntime] is stopped.
 * Nothing from Locus's vault goes into the environment: only the variables the agent names.
 */
class ExternalTerminals(
    private val scope: CoroutineScope,
    private val starter: TerminalStarter,
    private val root: String,
    private val blockReason: suspend (commandLine: String) -> String? = { null },
    private val onChange: (ExternalTerminalView) -> Unit = {},
    val maxRuntime: Duration = 10.minutes,
    private val maxBytes: Int = MAX_BYTES,
    /** How often at most the chat gets a running terminal's output ([VIEW_INTERVAL_MS]). */
    private val viewIntervalMs: Long = VIEW_INTERVAL_MS,
) {
    private class Running(val view: ExternalTerminalView, val process: TerminalProcess, val limit: Int) {
        val out = TerminalOutput(limit)
        val exit = CompletableDeferred<AcpTerminalExit>()

        @Volatile var killed = false
        var job: Job? = null

        /** The chat's next view, waiting out [VIEW_INTERVAL_MS] ([append]); null when none is due. */
        var shown: Job? = null

        /** The terminal as it stands. */
        fun snapshot(): ExternalTerminalView = synchronized(this) {
            view.copy(output = out.text(), truncated = out.truncated, exit = exit.takeIf { it.isCompleted }?.getCompleted(), stoppedByLocus = killed)
        }
    }

    private val terminals = ConcurrentHashMap<String, Running>()
    private val ids = AtomicLong(0)

    suspend fun create(request: AcpTerminalRequest): String {
        val cwd = request.cwd?.trimEnd('/')?.ifEmpty { "/" } ?: root
        if (cwd != root && ProjectFiles.relative(root, cwd) == null) {
            throw AcpException(AcpException.INVALID_PARAMS, "$cwd is outside the session's folder ($root).")
        }
        val line = request.commandLine()
        blockReason(line)?.let { throw AcpException(AcpException.INTERNAL_ERROR, it) }
        val process = starter.start(line, cwd, request.env)
        val id = "locus-term-${ids.incrementAndGet()}"
        val limit = request.outputByteLimit?.coerceAtMost(maxBytes.toLong())?.toInt() ?: maxBytes
        val t = Running(ExternalTerminalView(id, line, "", truncated = false, exit = null), process, limit)
        terminals[id] = t
        onChange(t.snapshot())
        t.job = scope.launch { run(t) }
        return id
    }

    private suspend fun run(t: Running) {
        try {
            val reader = scope.launch {
                t.process.pump { text -> append(t, text) }
            }
            val code = withTimeoutOrNull(maxRuntime) { t.process.awaitExit() }
            if (code == null) {
                t.killed = true
                append(t, "\n$RAN_TOO_LONG ${maxRuntime.inWholeMinutes} minutes.]\n")
                withContext(NonCancellable) { t.process.kill() }
            }
            // What it printed last, before its end is reported.
            withTimeoutOrNull(OUTPUT_GRACE) { reader.join() }
            reader.cancel()
            ended(t, if (t.killed) AcpTerminalExit(null, KILLED) else AcpTerminalExit(code, null))
        } catch (e: CancellationException) {
            withContext(NonCancellable) { t.process.kill() }
            ended(t, AcpTerminalExit(null, KILLED))
            throw e
        } finally {
            // Normally shown by [ended] already; this covers a failure that never got there.
            synchronized(t) { if (!t.exit.isCompleted) onChange(t.snapshot()) }
        }
    }

    /**
     * [t] ended with [exit], shown at once. Under [t]'s lock with the live view's check ([append]), so a live view built
     * before the end can't be handed over after it and leave the chat showing a running command.
     */
    private fun ended(t: Running, exit: AcpTerminalExit) {
        synchronized(t) {
            t.exit.complete(exit)
            onChange(t.snapshot())
        }
    }

    /**
     * [text] kept as [t]'s output. The chat sees the output at most every [VIEW_INTERVAL_MS]: each view copies all of it
     * (up to [maxBytes]), and a build prints many times a second. Its end is shown at once ([run]).
     */
    private fun append(t: Running, text: String) {
        synchronized(t) {
            t.out.append(text)
            if (t.shown?.isActive == true) return
            t.shown = scope.launch {
                delay(viewIntervalMs)
                // Not once it has ended (its end was shown) or been released (it's no longer the chat's). Checked and
                // handed over under the lock [ended] takes, so the end always comes last.
                synchronized(t) { if (!t.exit.isCompleted && terminals[t.view.id] === t) onChange(t.snapshot()) }
            }
        }
    }

    private fun get(id: String) = terminals[id] ?: throw AcpException(AcpException.RESOURCE_NOT_FOUND, "No terminal $id")

    fun output(id: String): AcpTerminalOutput {
        val v = get(id).snapshot()
        return AcpTerminalOutput(v.output, v.truncated, v.exit)
    }

    /** The terminal as it stands, for the chat; null once released or unknown. */
    fun peek(id: String): ExternalTerminalView? = terminals[id]?.snapshot()

    suspend fun waitForExit(id: String): AcpTerminalExit = get(id).exit.await()

    /** Stops the command; the terminal (and its output) stays until released. */
    suspend fun kill(id: String) {
        val t = get(id)
        if (t.exit.isCompleted) return
        t.killed = true
        t.process.kill()
        withTimeoutOrNull(OUTPUT_GRACE) { t.exit.await() }
    }

    /** Stops the command if it runs and forgets the terminal; returns it as it ended, for the transcript. */
    suspend fun release(id: String): ExternalTerminalView? {
        val t = terminals[id] ?: return null
        if (!t.exit.isCompleted) kill(id)
        terminals.remove(id)
        return t.snapshot()
    }

    /** Stops every command (the session ends); returns how each ended. */
    suspend fun closeAll(): List<ExternalTerminalView> = terminals.keys.toList().mapNotNull { release(it) }

    companion object {
        /** Most output kept for one terminal: 1 MiB. */
        const val MAX_BYTES = 1 shl 20

        /** What a command Locus stopped reports as its signal. */
        const val KILLED = "SIGKILL"

        /** How the line starts that ends the output of a command stopped at [maxRuntime]. */
        const val RAN_TOO_LONG = "[Locus stopped this command: it ran longer than"
        private val OUTPUT_GRACE = 2.seconds

        /** How often at most the chat gets a running terminal's output. */
        const val VIEW_INTERVAL_MS = 100L

        /** How many bytes [s] takes in UTF-8, the unit of the agent's `outputByteLimit`. */
        internal fun utf8Bytes(s: String): Int = TerminalOutput.utf8Bytes(s, 0, s.length)
    }
}

/** The chat with the terminals that [ended] (closed with the agent) out of the live ones, each kept in its tool call. */
internal fun ExternalChatState.withEnded(ended: List<ExternalTerminalView>): ExternalChatState =
    copy(transcript = ended.fold(transcript) { t, v -> t.withTerminal(v) }, terminals = terminals - ended.map { it.id }.toSet())

/** The terminal [view] as it ended, kept in each tool call that shows it, so the chat shows it after a restart. */
fun ExternalTranscript.withTerminal(view: ExternalTerminalView): ExternalTranscript = copy(
    items = items.map { i ->
        if (i !is ExternalItem.Tool || i.call.content.none { it is AcpToolContent.Terminal && it.id == view.id }) return@map i
        i.copy(
            call = i.call.copy(
                content = i.call.content.map { c ->
                    if (c is AcpToolContent.Terminal && c.id == view.id) {
                        AcpToolContent.Terminal(view.id, view.output.takeLast(AcpToolContent.MAX_TEXT), view.exit?.exitCode, view.exit?.signal, view.truncated || view.output.length > AcpToolContent.MAX_TEXT)
                    } else {
                        c
                    }
                },
            ),
        )
    },
)
