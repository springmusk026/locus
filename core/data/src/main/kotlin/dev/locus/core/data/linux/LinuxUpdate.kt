package dev.locus.core.data.linux

import dev.locus.core.data.R
import dev.locus.core.data.mcp.LocalLaunch
import dev.locus.core.linux.CommandResult
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.SystemCarry
import dev.locus.core.linux.SystemCarry.Journal
import kotlinx.coroutines.CancellationException

/**
 * The coding agents Locus installs in Linux with its own recipes (docs/design/external-agents.md), so an
 * update installs them again with the same steps rather than copying their programs into a new release.
 */
interface LinuxAgentRecipes {
    /** The ids of Locus's agents whose programs are in Linux now. */
    suspend fun installed(): List<String>

    /** The agent's name, as the lists show it; null when Locus no longer knows the agent. */
    fun name(id: String): String?

    /** Its install script, run in Linux; null when Locus no longer knows how to install it. */
    fun script(id: String): String?

    /** No agents (tests, and builds without them). */
    object None : LinuxAgentRecipes {
        override suspend fun installed(): List<String> = emptyList()
        override fun name(id: String): String? = null
        override fun script(id: String): String? = null
    }
}

/**
 * What an update or reinstall will do, for the sheet that asks first: Alpine [from] to [to] (the same
 * for a reinstall), the apk [packages] and coding [agents] (names) that are installed again, and the old
 * system's folders that go to the backup.
 */
data class LinuxUpdatePreview(
    val from: String,
    val to: String,
    val packages: List<String>,
    val agents: List<String>,
    val backedUp: List<String>,
) {
    val isUpdate: Boolean get() = from != to
}

/** Why one package or agent wasn't installed again. */
enum class ReinstallProblem {
    /** apk has no package by that name in the new release: renamed or removed upstream. */
    Missing,
    TimedOut,

    /** Locus no longer knows how to install that agent. */
    UnknownAgent,

    /** Anything else; the detail is the last line apk or the script printed. */
    Failed,
}

/** One package or agent that didn't come back, with why ([detail]: the program's own last line, when any). */
data class ReinstallFailure(val name: String, val problem: ReinstallProblem, val detail: String = "")

/**
 * The last update or reinstall as the Linux card shows it: from [from] to [to]; what came back
 * ([reinstalled], packages then agents by name), what didn't ([failed]), what's still to do when it
 * stopped ([pending], e.g. offline), and where the old system's settings went ([backup], [backedUp]).
 */
data class LinuxUpdateReport(
    val from: String,
    val to: String,
    val reinstalled: List<String>,
    val failed: List<ReinstallFailure>,
    val pending: List<String>,
    val backup: String?,
    val backedUp: List<String>,
    /** Every package and agent was tried; false while some wait for Try again. */
    val finished: Boolean,
) {
    val isUpdate: Boolean get() = from != to

    companion object {
        fun of(journal: Journal, agents: LinuxAgentRecipes): LinuxUpdateReport? {
            if (journal.step != SystemCarry.Step.REINSTALLING && journal.step != SystemCarry.Step.DONE) return null
            val agentName = { id: String -> agents.name(id) ?: id }
            val failed = journal.failed.map { (key, reason) ->
                val name = if (key.startsWith(AGENT_PREFIX)) agentName(key.removePrefix(AGENT_PREFIX)) else key
                failure(name, reason)
            }
            val done = journal.packages.filter { it in journal.done } + journal.agents.filter { Journal.agentKey(it) in journal.done }.map(agentName)
            // Done means every item was tried; failed ones stay listed under failed, not pending.
            val pending = if (journal.step == SystemCarry.Step.DONE) {
                emptyList()
            } else {
                journal.pendingPackages.filter { it !in journal.failed } + journal.pendingAgents.filter { Journal.agentKey(it) !in journal.failed }.map(agentName)
            }
            return LinuxUpdateReport(journal.from, journal.to, done, failed, pending, journal.backup, journal.backedUp, journal.step == SystemCarry.Step.DONE)
        }

        private const val AGENT_PREFIX = "agent:"

        private fun failure(name: String, reason: String): ReinstallFailure = when {
            reason == REASON_MISSING -> ReinstallFailure(name, ReinstallProblem.Missing)
            reason == REASON_TIMED_OUT -> ReinstallFailure(name, ReinstallProblem.TimedOut)
            reason == REASON_UNKNOWN_AGENT -> ReinstallFailure(name, ReinstallProblem.UnknownAgent)
            else -> ReinstallFailure(name, ReinstallProblem.Failed, reason)
        }

        internal const val REASON_MISSING = "missing"
        internal const val REASON_TIMED_OUT = "timed-out"
        internal const val REASON_UNKNOWN_AGENT = "unknown-agent"
    }
}

/**
 * Runs an update or reinstall that keeps the user's home (docs/design/linux-setup.md, "Updates keep your
 * home") for [LinuxSetup]: plans it, has [linux] put the new system in place, then installs the packages
 * the user added and Locus's coding agents again, recording each in the journal as it goes, so an
 * update that stops (offline, cancelled, the app killed) carries on from there with Try again.
 */
internal class LinuxUpdater(
    private val linux: LinuxOps,
    private val agents: LinuxAgentRecipes,
    private val progress: (EngineText, Float?) -> Unit,
) {
    /** What [start] would do now. */
    suspend fun preview(extra: List<String> = emptyList(), extraAgents: List<String> = emptyList()): LinuxUpdatePreview {
        val plan = linux.planUpdate()
        val ids = (runCatching { agents.installed() }.getOrDefault(emptyList()) + extraAgents).distinct()
        return LinuxUpdatePreview(plan.from, plan.to, (plan.packages + extra).distinct(), ids.map { agents.name(it) ?: it }, plan.backedUp)
    }

    /**
     * Records what to install again ([extra]: apk names of the offered tools that were installed, in case
     * the old system's package list can't be read, and what an earlier update still had to put back, with
     * [extraAgents]), then has the new system put in place. Throws as [LinuxOps.replaceSystem] does; the
     * old system is untouched then.
     */
    suspend fun start(stamp: String, extra: List<String>, extraAgents: List<String> = emptyList()): Journal {
        progress(EngineText.Res(R.string.data_linux_phase_planning), null)
        val plan = linux.planUpdate()
        val ids = (runCatching { agents.installed() }.getOrDefault(emptyList()) + extraAgents).distinct()
        val journal = Journal(stamp, plan.from, plan.to, SystemCarry.Step.PLANNED, (plan.packages + extra).distinct(), ids)
        return linux.replaceSystem(journal)
    }

    /**
     * Installs [journal]'s packages and agents not installed yet. Returns the journal: [SystemCarry.Step.DONE]
     * once each was tried, or still [SystemCarry.Step.REINSTALLING] with [Outcome.error] when Alpine's
     * servers couldn't be reached (nothing could be installed).
     */
    suspend fun reinstall(journal: Journal): Outcome {
        var j = journal
        val packages = j.pendingPackages
        val agentIds = j.pendingAgents
        if (packages.isNotEmpty() || agentIds.isNotEmpty()) {
            progress(EngineText.Res(R.string.data_linux_phase_updating), null)
            val update = linux.run("apk update", timeoutMs = UPDATE_TIMEOUT_MS, maxChars = OUTPUT_CHARS)
            if (update.exitCode != 0) {
                val why = EngineText.Res(if (update.timedOut) R.string.data_linux_update_timed_out else R.string.data_linux_update_unreachable)
                return Outcome(j, why)
            }
        }
        if (packages.isNotEmpty()) j = reinstallPackages(j, packages)
        agentIds.forEachIndexed { i, id ->
            val name = agents.name(id) ?: id
            progress(EngineText.Res(R.string.data_linux_phase_reinstalling_agent, name, i + 1, agentIds.size), i.toFloat() / agentIds.size)
            val key = Journal.agentKey(id)
            val script = agents.script(id)
            val reason = if (script == null) LinuxUpdateReport.REASON_UNKNOWN_AGENT else attempt(script, AGENT_TIMEOUT_MS)
            j = j.record(key, reason)
            linux.saveUpdateJournal(j)
        }
        j = j.copy(step = SystemCarry.Step.DONE)
        linux.saveUpdateJournal(j)
        return Outcome(j, null)
    }

    /** All of [packages] in one `apk add` (quick when they're all there); one by one when that fails, to say which didn't. */
    private suspend fun reinstallPackages(journal: Journal, packages: List<String>): Journal {
        var j = journal
        progress(EngineText.Plural(R.plurals.data_linux_phase_reinstalling_packages, packages.size, packages.size), 0f)
        val all = linux.run(apkAdd(packages), timeoutMs = ALL_TIMEOUT_MS, maxChars = OUTPUT_CHARS)
        if (all.exitCode == 0) {
            packages.forEach { j = j.record(it, null) }
        } else {
            packages.forEachIndexed { i, p ->
                progress(EngineText.Res(R.string.data_linux_phase_reinstalling_package, p, i + 1, packages.size), i.toFloat() / packages.size)
                j = j.record(p, attempt(apkAdd(listOf(p)), PACKAGE_TIMEOUT_MS))
                linux.saveUpdateJournal(j)
            }
        }
        linux.saveUpdateJournal(j)
        return j
    }

    /** Runs [command]; null when it worked, else why it didn't (a [LinuxUpdateReport] reason). */
    private suspend fun attempt(command: String, timeoutMs: Long): String? {
        val r = try {
            linux.run(command, timeoutMs = timeoutMs, maxChars = OUTPUT_CHARS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            return e.message ?: e::class.simpleName.orEmpty()
        }
        return reason(r)
    }

    /** The outcome of one reinstall run: the journal as it now stands, and why it stopped early ([error]). */
    data class Outcome(val journal: Journal, val error: EngineText?)

    companion object {
        /** Why [r] failed, as a [LinuxUpdateReport] reason; null when it worked. */
        internal fun reason(r: CommandResult): String? = when {
            r.exitCode == 0 -> null
            r.timedOut -> LinuxUpdateReport.REASON_TIMED_OUT
            "no such package" in r.output -> LinuxUpdateReport.REASON_MISSING
            else -> r.output.trim().lines().lastOrNull { it.isNotBlank() }?.trim()?.take(MAX_DETAIL) ?: "exit ${r.exitCode}"
        }

        private fun apkAdd(names: List<String>) = "apk add --no-progress " + names.joinToString(" ") { LocalLaunch.shellQuote(it) }

        private fun Journal.record(key: String, reason: String?): Journal = if (reason == null) {
            copy(done = (done + key).distinct(), failed = failed - key)
        } else {
            copy(failed = failed + (key to reason))
        }

        private const val UPDATE_TIMEOUT_MS = 5 * 60_000L
        private const val ALL_TIMEOUT_MS = 30 * 60_000L
        private const val PACKAGE_TIMEOUT_MS = 10 * 60_000L
        private const val AGENT_TIMEOUT_MS = 20 * 60_000L
        private const val OUTPUT_CHARS = 6_000
        private const val MAX_DETAIL = 200
    }
}
