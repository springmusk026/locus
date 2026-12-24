package dev.locus.core.data.acp

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxNotInstalledException
import dev.locus.core.linux.PipedLife
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** How Locus learns an agent's plan quota (docs/design/external-agents.md, "Plan quota"). */
enum class QuotaSupport {
    /** Asked of the vendor's own tool in Locus's Linux (Codex, Copilot, Kiro), now and then and on Refresh. */
    PROBE,

    /** Told by the agent after each turn (Claude): nothing to ask. */
    AFTER_TURN,

    /** Only the user may ask, in the terminal (Antigravity: Google doesn't support other apps reading it). */
    TERMINAL,

    /** No plan of its own (OpenCode: its provider's), or unknown (custom agents). */
    NONE,
}

/** Why the plan couldn't be read just now. */
enum class QuotaProblem {
    /** The vendor couldn't be reached (no network, its server down). */
    OFFLINE,

    /** The tool says it isn't signed in. */
    SIGNED_OUT,

    /** It answered in a form Locus doesn't know (a new version): no numbers rather than wrong ones. */
    UNREADABLE,

    /** No answer within 30 seconds. */
    TIMED_OUT,

    /** Locus's Linux isn't set up. */
    LINUX_MISSING,

    /** It failed some other way. */
    FAILED,
}

/** An agent's plan as Locus knows it: the last good reading, whether it's being read now, and why the last try failed. */
data class AgentQuotaState(
    val quota: AgentQuota? = null,
    val checking: Boolean = false,
    val problem: QuotaProblem? = null,
    /** When it was last asked, epoch ms (successful or not): the refresh policy's clock. */
    val checkedAt: Long? = null,
)

/** What an agent says about its plan in passing, during a chat. */
sealed interface QuotaSignal {
    /** One window of the plan (Claude's `_claude/rateLimit`). */
    data class Window(val window: QuotaWindow) : QuotaSignal

    /** Credits a turn used (Kiro's `meteringUsage`). */
    data class Credits(val credits: Double) : QuotaSignal

    companion object {
        /** What [update] says about the plan, if anything. */
        fun of(update: AcpUpdate): QuotaSignal? = when (update) {
            is AcpUpdate.Usage -> update.planLimit?.let(::Window)
            is AcpUpdate.PlanLimit -> Window(update.window)
            is AcpUpdate.Metering -> Credits(update.credits)
            else -> null
        }
    }
}

/** One run of a probe in Locus's Linux. [exitCode] null: it was stopped at its time limit. */
data class QuotaRun(val exitCode: Int?, val output: String)

/** Runs the vendors' tools for [AgentQuotas]: in Locus's Linux, or a fake in tests. Throws [LinuxNotInstalledException]. */
interface QuotaRunner {
    /** Runs [command] with its input closed; its output (both streams). */
    suspend fun run(command: String, timeoutMs: Long): QuotaRun

    /** Starts [command], writes [input] and reads its stdout until [done] says it has its answer, or [timeoutMs]; then stops it. */
    suspend fun exchange(command: String, input: String, timeoutMs: Long, done: (String) -> Boolean): String
}

/** Where the last good readings are kept across restarts: a small JSON file in no-backup storage, or nowhere (tests). */
class QuotaStore(private val file: File?) {
    private val serializer = MapSerializer(String.serializer(), AgentQuota.serializer())

    fun load(): Map<String, AgentQuota> = file?.takeIf { it.isFile }?.let { f ->
        runCatching { AcpConnection.JSON.decodeFromString(serializer, f.readText()) }.getOrNull()
    }.orEmpty()

    fun save(quotas: Map<String, AgentQuota>) {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(AcpConnection.JSON.encodeToString(serializer, quotas))
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        }
    }
}

/**
 * Each coding agent's plan quota (docs/design/external-agents.md, "Plan quota"), read only through the vendor's own
 * tool in Locus's Linux or what the agent says over ACP: Locus never reads a token and never asks for a key.
 *
 * - Passive first: Claude's windows after each turn ([onSignal]); Kiro's credits per turn are kept per chat.
 * - Active checks ([refresh]) run one at a time, each under `timeout 30` with its input closed (or only the request
 *   written), never in a loop of their own: when the Agents screen or a chat shows, after a Codex turn, or on Refresh.
 *   Codex at most every 5 minutes, Copilot and Kiro every 15, unless the user taps Refresh.
 * - Antigravity is never read: Google says reading consumer quota from other apps isn't supported, so its row offers
 *   `agy usage` in Locus's terminal for the user to run.
 * - Only on the phone: an agent on an SSH machine may be signed in to another account.
 *
 * The last good reading is kept with its time, in memory and in a small file, so a failed check shows "as of".
 */
@Singleton
class AgentQuotas internal constructor(
    private val runner: QuotaRunner,
    private val store: QuotaStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Inject constructor(linux: LinuxEnvironment, @ApplicationContext context: Context, @ApplicationScope scope: CoroutineScope) :
        this(LinuxQuotaRunner(linux), QuotaStore(File(context.noBackupFilesDir, STORE_FILE)), scope)

    private val _states = MutableStateFlow<Map<String, AgentQuotaState>>(emptyMap())

    /** Each agent's plan as known, by agent id. */
    val states: StateFlow<Map<String, AgentQuotaState>> = _states.asStateFlow()

    private val _chatCredits = MutableStateFlow<Map<String, Double>>(emptyMap())

    /** Credits each chat's turns used so far, by chat id, for agents that say (Kiro). Not kept across restarts. */
    val chatCredits: StateFlow<Map<String, Double>> = _chatCredits.asStateFlow()

    /** One check at a time: each starts a Node or Go program, and phones are short of memory. */
    private val oneAtATime = Mutex()

    init {
        scope.launch(Dispatchers.IO) {
            val saved = store.load()
            // Anything read before the file was, wins.
            _states.update { now -> saved.mapValues { (_, q) -> AgentQuotaState(quota = q) } + now }
        }
    }

    /**
     * Reads [agentId]'s plan again when its policy allows: not while it's being read, and (unless [force], the user's
     * Refresh) not sooner than its interval after the last try. Queued behind any check running.
     */
    fun refresh(spec: ExternalAgentSpec, force: Boolean = false) {
        if (support(spec.id) != QuotaSupport.PROBE || !due(spec.id, force)) return
        _states.update { it + (spec.id to (it[spec.id] ?: AgentQuotaState()).copy(checking = true)) }
        scope.launch {
            oneAtATime.withLock {
                // Another check may have read it while this one waited.
                if (!force && _states.value[spec.id]?.checkedAt?.let { clock() - it < interval(spec.id) } == true) {
                    _states.update { it + (spec.id to it.getValue(spec.id).copy(checking = false)) }
                    return@withLock
                }
                val outcome = try {
                    QuotaProbes.read(spec, runner, clock)
                } catch (e: CancellationException) {
                    _states.update { s -> s + (spec.id to (s[spec.id] ?: AgentQuotaState()).copy(checking = false)) }
                    throw e
                } catch (@Suppress("SwallowedException") e: LinuxNotInstalledException) {
                    // Its message is the setup screen's business; here it only means "set up Linux first".
                    QuotaProbes.Outcome(null, QuotaProblem.LINUX_MISSING)
                }
                record(spec.id, outcome)
            }
        }
    }

    /** [refresh] for each of [specs] (the agents installed and signed in), one after another. */
    fun refreshAll(specs: List<ExternalAgentSpec>) = specs.forEach { refresh(it) }

    /** After a turn on the phone: Codex's windows moved (Claude's came with the turn; Copilot's and Kiro's monthly ones barely move). */
    fun afterTurn(spec: ExternalAgentSpec) {
        if (spec.id == CODEX) refresh(spec)
    }

    /** What [agentId]'s agent said in passing in chat [chatId] on the phone. */
    fun onSignal(agentId: String, chatId: String, signal: QuotaSignal) {
        when (signal) {
            is QuotaSignal.Window -> {
                val now = clock()
                _states.update { s ->
                    val old = s[agentId] ?: AgentQuotaState()
                    val quota = old.quota?.takeIf { it.source == AgentQuota.Source.CLAUDE_TURN }?.with(signal.window, now)
                        ?: AgentQuota(listOf(signal.window), null, now, AgentQuota.Source.CLAUDE_TURN)
                    s + (agentId to old.copy(quota = quota, problem = null, checkedAt = now))
                }
                persist()
            }
            is QuotaSignal.Credits -> _chatCredits.update { it + (chatId to (it[chatId] ?: 0.0) + signal.credits) }
        }
    }

    private fun due(agentId: String, force: Boolean): Boolean {
        val state = _states.value[agentId]
        val last = state?.checkedAt
        return when {
            state?.checking == true -> false
            force || last == null -> true
            else -> clock() - last >= interval(agentId)
        }
    }

    private fun record(agentId: String, outcome: QuotaProbes.Outcome) {
        val now = clock()
        _states.update { s ->
            val old = s[agentId] ?: AgentQuotaState()
            // A reading from Codex's session file is older than one from its server: it's kept only when it's newer than what's known.
            val quota = outcome.quota?.takeIf { q -> old.quota == null || q.asOf >= old.quota.asOf } ?: old.quota
            s + (agentId to AgentQuotaState(quota, checking = false, problem = outcome.problem, checkedAt = now))
        }
        if (outcome.quota != null) persist()
    }

    private fun persist() {
        val quotas = _states.value.mapNotNull { (id, s) -> s.quota?.let { id to it } }.toMap()
        scope.launch(Dispatchers.IO) { store.save(quotas) }
    }

    companion object {
        const val CLAUDE = "claude-acp"
        const val CODEX = "codex-acp"
        const val COPILOT = "github-copilot-cli"
        const val KIRO = "kiro"
        const val ANTIGRAVITY = "antigravity-acp"
        const val OPENCODE = "opencode"

        /** What the user runs in the terminal to see Antigravity's quota. */
        const val ANTIGRAVITY_COMMAND = "agy usage"

        private const val STORE_FILE = "agent-quota.json"
        private const val MINUTE = 60_000L
        private const val CODEX_EVERY = 5 * MINUTE
        private const val MONTHLY_EVERY = 15 * MINUTE

        /** How [agentId]'s plan is known. */
        fun support(agentId: String): QuotaSupport = when (agentId) {
            CODEX, COPILOT, KIRO -> QuotaSupport.PROBE
            CLAUDE -> QuotaSupport.AFTER_TURN
            ANTIGRAVITY -> QuotaSupport.TERMINAL
            else -> QuotaSupport.NONE
        }

        /** The least time between two checks of [agentId] that the user didn't ask for. */
        fun interval(agentId: String): Long = if (agentId == CODEX) CODEX_EVERY else MONTHLY_EVERY
    }
}

/** The checks themselves: the command per vendor and how its answer is read. */
internal object QuotaProbes {
    data class Outcome(val quota: AgentQuota?, val problem: QuotaProblem?)

    /** Each probe's own limit, inside the shell's `timeout 30`. */
    private const val LIMIT_SECONDS = 30
    private const val WAIT_MS = 35_000L

    private const val CODEX_REQUEST = 2
    private const val COPILOT_REQUEST = 1

    /**
     * `codex app-server` (JSONL): initialize, initialized, then `account/rateLimits/read`. Run by the Codex binary
     * codex-acp bundles ([AgentCatalog.CODEX]); stderr dropped.
     */
    internal val CODEX_COMMAND = "exec 2>/dev/null\n${AgentCatalog.CODEX}\nexec timeout $LIMIT_SECONDS \"\$@\" app-server"
    internal val CODEX_INPUT = listOf(
        """{"id":1,"method":"initialize","params":{"clientInfo":{"name":"locus","version":"1"}}}""",
        """{"method":"initialized"}""",
        """{"id":$CODEX_REQUEST,"method":"account/rateLimits/read"}""",
    ).joinToString("\n", postfix = "\n")

    /** Codex's newest session file's last `token_count` line, with the file's time: read when its server can't be. */
    internal const val CODEX_SESSION_COMMAND = "d=\"\${CODEX_HOME:-\$HOME/.codex}/sessions\"; " +
        "f=\$(find \"\$d\" -type f -name 'rollout-*.jsonl' 2>/dev/null | sort | tail -n 1); [ -n \"\$f\" ] || exit 3; " +
        "echo \"@@mtime \$(stat -c %Y \"\$f\")\"; grep '\"token_count\"' \"\$f\" | tail -n 1"

    /** Copilot's headless server (JSON-RPC with Content-Length frames): `account.getQuota`. */
    internal const val COPILOT_COMMAND = "exec 2>/dev/null; exec timeout $LIMIT_SECONDS copilot --headless --no-auto-update --stdio"
    internal val COPILOT_INPUT: String = """{"jsonrpc":"2.0","id":$COPILOT_REQUEST,"method":"account.getQuota","params":{}}""".let { body ->
        "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n\r\n$body"
    }

    /** Kiro's `/usage`, handled by kiro-cli itself (no model call), as JSON lines. */
    internal const val KIRO_COMMAND = "exec timeout $LIMIT_SECONDS kiro-cli chat --output-format stream-json \"/usage\" </dev/null"

    private val SIGNED_OUT = Regex("""(?i)not (logged|signed) in|please (log|sign) in|login required|unauthori[sz]ed|no (auth|credentials)""")
    private val OFFLINE = Regex("""(?i)network|dns|lookup|could not resolve|connection (refused|reset)|connect(ion)? (error|failed)|unreachable|offline|error sending request|timed out|timeout""")

    suspend fun read(spec: ExternalAgentSpec, runner: QuotaRunner, clock: () -> Long): Outcome = when (spec.id) {
        AgentQuotas.CODEX -> codex(spec, runner, clock)
        AgentQuotas.COPILOT -> copilot(spec, runner, clock)
        AgentQuotas.KIRO -> kiro(spec, runner, clock)
        else -> Outcome(null, QuotaProblem.FAILED)
    }

    private suspend fun codex(spec: ExternalAgentSpec, runner: QuotaRunner, clock: () -> Long): Outcome {
        val out = runner.exchange(spec.onPhone(CODEX_COMMAND), CODEX_INPUT, WAIT_MS) { QuotaParsers.codexAnswer(it, CODEX_REQUEST) != null }
        val answer = QuotaParsers.codexAnswer(out, CODEX_REQUEST)
        val read = answer?.first?.let { QuotaParsers.codexRateLimits(it, clock()) }
        val problem = when {
            read != null -> null
            answer == null -> if (out.isBlank()) QuotaProblem.TIMED_OUT else QuotaProblem.FAILED
            answer.second != null -> problemOf(answer.second.orEmpty()) ?: QuotaProblem.FAILED
            else -> QuotaProblem.UNREADABLE
        }
        // Signed out, the file says nothing current; otherwise its last turn's limits are better than none.
        val file = if (read == null && problem != QuotaProblem.SIGNED_OUT) {
            runner.run(CODEX_SESSION_COMMAND, WAIT_MS).takeIf { it.exitCode == 0 }?.let { QuotaParsers.codexSessionFile(it.output) }
        } else {
            null
        }
        return Outcome(read ?: file, problem)
    }

    private suspend fun copilot(spec: ExternalAgentSpec, runner: QuotaRunner, clock: () -> Long): Outcome {
        val out = runner.exchange(spec.onPhone(COPILOT_COMMAND), COPILOT_INPUT, WAIT_MS) { QuotaParsers.copilotAnswer(it, COPILOT_REQUEST) != null }
        val answer = QuotaParsers.copilotAnswer(out, COPILOT_REQUEST)
        val quota = answer?.first?.let { QuotaParsers.copilotQuota(it, clock()) }
        val message = answer?.second.orEmpty()
        val problem = when {
            quota != null -> null
            answer == null -> if (out.isBlank()) QuotaProblem.TIMED_OUT else QuotaProblem.FAILED
            answer.first != null -> QuotaProblem.UNREADABLE
            // Offline it says "Not authenticated" too (its sign-in check asks GitHub): Locus's own check knows it's signed in.
            QuotaParsers.copilotNotAuthenticated(message) -> QuotaProblem.OFFLINE
            else -> problemOf(message) ?: QuotaProblem.FAILED
        }
        return Outcome(quota, problem)
    }

    private suspend fun kiro(spec: ExternalAgentSpec, runner: QuotaRunner, clock: () -> Long): Outcome {
        val run = runner.run(spec.onPhone(KIRO_COMMAND), WAIT_MS)
        QuotaParsers.kiroUsage(run.output, clock())?.let { return Outcome(it, null) }
        val problem = when {
            run.exitCode == null -> QuotaProblem.TIMED_OUT
            else -> problemOf(run.output) ?: QuotaProblem.UNREADABLE
        }
        return Outcome(null, problem)
    }

    /** What an error message says went wrong, when it says. */
    internal fun problemOf(message: String): QuotaProblem? = when {
        SIGNED_OUT.containsMatchIn(message) -> QuotaProblem.SIGNED_OUT
        OFFLINE.containsMatchIn(message) -> QuotaProblem.OFFLINE
        else -> null
    }
}

/** [QuotaRunner] in Locus's Linux. */
private class LinuxQuotaRunner(private val linux: LinuxEnvironment) : QuotaRunner {
    override suspend fun run(command: String, timeoutMs: Long): QuotaRun {
        val result = linux.run(command, timeoutMs = timeoutMs, maxChars = MAX_CHARS)
        return QuotaRun(result.exitCode.takeUnless { result.timedOut }, result.output)
    }

    override suspend fun exchange(command: String, input: String, timeoutMs: Long, done: (String) -> Boolean): String {
        val process = linux.startPiped(command, emptyMap())
        val text = StringBuilder()
        try {
            // A quota check cancelled meanwhile stops the program at once, rather than when its time runs out (#533).
            PipedLife.readStoppable(stop = { linux.stopPiped(process) }) {
                runCatching {
                    process.outputStream.write(input.toByteArray(Charsets.UTF_8))
                    process.outputStream.flush()
                }
                // Reads block: at the limit the program is stopped, which ends its output. (stderr goes to /dev/null.)
                val limit = launch {
                    delay(timeoutMs)
                    linux.stopPiped(process)
                }
                try {
                    val reader = process.inputStream.reader(Charsets.UTF_8)
                    val chunk = CharArray(BUFFER)
                    var answered = false
                    var n = runCatching { reader.read(chunk) }.getOrDefault(-1)
                    while (n >= 0 && !answered) {
                        text.append(chunk, 0, n)
                        if (text.length > MAX_CHARS) text.delete(0, text.length - MAX_CHARS)
                        answered = done(text.toString())
                        if (!answered) n = runCatching { reader.read(chunk) }.getOrDefault(-1)
                    }
                } finally {
                    limit.cancel()
                }
            }
        } finally {
            withContext(NonCancellable) { linux.stopPiped(process) }
        }
        return text.toString()
    }

    companion object {
        private const val MAX_CHARS = 256_000
        private const val BUFFER = 4_096
    }
}
