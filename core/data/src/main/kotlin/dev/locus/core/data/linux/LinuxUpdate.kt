package dev.locus.core.data.linux

import dev.locus.core.data.R
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.SystemCarry
import dev.locus.core.linux.SystemCarry.Journal
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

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

    /** What its script needs of the coroutine that runs it ([dev.locus.core.linux.AndroidPrograms]). */
    fun context(id: String): CoroutineContext = EmptyCoroutineContext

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

    /** Another apk command held the package database; trying again later works. */
    Locked,

    /** Anything else; the detail is the last line apk or the script printed. */
    Failed,
}

/** One package or agent that didn't come back, with why ([detail]: the program's own last line, when any). */
data class ReinstallFailure(val name: String, val problem: ReinstallProblem, val detail: String = "") {
    companion object {
        /** [name]'s failure from a journal reason ([LinuxUpdateReport.REASON_MISSING] and the others, or apk's last line). */
        fun of(name: String, reason: String): ReinstallFailure = when (reason) {
            LinuxUpdateReport.REASON_MISSING -> ReinstallFailure(name, ReinstallProblem.Missing)
            LinuxUpdateReport.REASON_TIMED_OUT -> ReinstallFailure(name, ReinstallProblem.TimedOut)
            LinuxUpdateReport.REASON_UNKNOWN_AGENT -> ReinstallFailure(name, ReinstallProblem.UnknownAgent)
            LinuxUpdateReport.REASON_LOCKED -> ReinstallFailure(name, ReinstallProblem.Locked)
            else -> ReinstallFailure(name, ReinstallProblem.Failed, reason)
        }
    }
}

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
    /** The apk names among [failed] (not agents), which Try again installs again. */
    val failedPackages: List<String> = emptyList(),
    /** What Finish installs: the packages and agents not installed yet, failed ones included. */
    val finishPackages: Int = 0,
    val finishAgents: Int = 0,
) {
    val isUpdate: Boolean get() = from != to

    companion object {
        fun of(journal: Journal, agents: LinuxAgentRecipes): LinuxUpdateReport? {
            if (journal.step != SystemCarry.Step.REINSTALLING && journal.step != SystemCarry.Step.DONE) return null
            val agentName = { id: String -> agents.name(id) ?: id }
            val failed = journal.failed.map { (key, reason) ->
                val name = if (key.startsWith(AGENT_PREFIX)) agentName(key.removePrefix(AGENT_PREFIX)) else key
                ReinstallFailure.of(name, reason)
            }
            val done = journal.packages.filter { it in journal.done } + journal.agents.filter { Journal.agentKey(it) in journal.done }.map(agentName)
            // Done means every item was tried; failed ones stay listed under failed, not pending.
            val pending = if (journal.step == SystemCarry.Step.DONE) {
                emptyList()
            } else {
                journal.pendingPackages.filter { it !in journal.failed } + journal.pendingAgents.filter { Journal.agentKey(it) !in journal.failed }.map(agentName)
            }
            val failedPackages = journal.failed.keys.filterNot { it.startsWith(AGENT_PREFIX) }
            return LinuxUpdateReport(
                journal.from, journal.to, done, failed, pending, journal.backup, journal.backedUp, journal.step == SystemCarry.Step.DONE, failedPackages,
                finishPackages = journal.pendingPackages.size, finishAgents = journal.pendingAgents.size,
            )
        }

        internal const val AGENT_PREFIX = "agent:"

        internal const val REASON_MISSING = "missing"
        internal const val REASON_TIMED_OUT = "timed-out"
        internal const val REASON_UNKNOWN_AGENT = "unknown-agent"

        /** apk's database was locked by another apk command: never recorded in a journal ([record]). */
        internal const val REASON_LOCKED = "apk-locked"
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
    private val installer = PackageInstaller(linux, progress)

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
            installer.refreshIndex()?.let { return Outcome(j, it) }
        }
        installer.install(packages) { results ->
            results.forEach { (name, reason) -> j = j.record(name, reason) }
            linux.saveUpdateJournal(j)
        }
        agentIds.forEachIndexed { i, id ->
            val name = agents.name(id) ?: id
            progress(EngineText.Res(R.string.data_linux_phase_reinstalling_agent, name, i + 1, agentIds.size), i.toFloat() / agentIds.size)
            val key = Journal.agentKey(id)
            val script = agents.script(id)
            val reason = if (script == null) LinuxUpdateReport.REASON_UNKNOWN_AGENT else withContext(agents.context(id)) { installer.attempt(script, AGENT_TIMEOUT_MS) }
            j = j.record(key, reason)
            linux.saveUpdateJournal(j)
        }
        j = j.copy(step = SystemCarry.Step.DONE)
        linux.saveUpdateJournal(j)
        return Outcome(j, null)
    }

    /** The outcome of one reinstall run: the journal as it now stands, and why it stopped early ([error]). */
    data class Outcome(val journal: Journal, val error: EngineText?)

    companion object {
        private const val AGENT_TIMEOUT_MS = 20 * 60_000L
    }
}
