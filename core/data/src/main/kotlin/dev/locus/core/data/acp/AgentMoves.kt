package dev.locus.core.data.acp

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.ToolException
import dev.locus.core.data.agent.ExternalRuns
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.remote.RemoteExecution
import dev.locus.core.data.remote.SyncReport
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.ssh.SshService
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProjectRemote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** How the project's files get to where a chat goes on. */
enum class MoveFiles {
    /** The project's own sync, from the phone to the machine it's linked to. */
    SYNC_UP,

    /** The same sync, from that machine to the phone. */
    SYNC_DOWN,

    /** Nothing copies them: another folder, or no link between the two places. */
    NONE,
}

/** What the user reads before a chat goes on elsewhere; nothing was changed to make it. */
data class MovePlan(
    val note: String,
    val files: MoveFiles,
    /** By name, what a [MoveFiles.SYNC_UP] leaves on the phone: secrets, then folders (git, dependencies, builds) and files too large. */
    val secrets: List<String> = emptyList(),
    val stays: List<String> = emptyList(),
    /** The files this chat's agent changed, for [MoveFiles.NONE]: they're only in the old folder. */
    val changed: List<String> = emptyList(),
)

/** One "Continue on…" of a chat, while it runs and until its sheet closes. */
data class MoveRun(val request: AgentMoves.Request, val step: Step, val problem: MoveProblem? = null, /** The new chat, once it's there. */ val chatId: String? = null) {
    enum class Step { CHECKING, STOPPING, FILES, SWITCHING }

    val running: Boolean get() = problem == null && chatId == null
}

/** Why a chat didn't go on elsewhere. The old chat is as it was in each case. */
sealed interface MoveProblem {
    /** The agent isn't ready there ([MachineAgents.states], [ExternalAgents.statuses] say how). */
    data object NotReady : MoveProblem

    /** The machine or its folder there: [message] in the connection's words, null when the folder is gone. */
    data class Target(val message: String?) : MoveProblem

    /** A message of the chat is still on its way, its files being copied or uploaded to the old place. */
    data object Sending : MoveProblem

    /** The old machine can't be reached, so nobody knows whether the agent still works there. Going on anyway is the user's call. */
    data class OldAway(val message: String) : MoveProblem

    /** The old machine says some of the agent still runs. */
    data object StillThere : MoveProblem

    /**
     * Files that changed in both places ([conflicts]), or that couldn't be copied ([left]). Going [up] the machine's stay as
     * they are; coming back they're on the phone now and the phone's are in the workspace trash, as after every sync.
     * Going on anyway is the user's call.
     */
    data class Files(val conflicts: List<String>, val left: List<String>, val up: Boolean) : MoveProblem

    data class Failed(val message: String) : MoveProblem
}

/**
 * "Continue on…" (docs/design/external-agents.md): a coding agent's chat goes on on the phone or another of the user's
 * machines, in a new session that starts from a note ([HandoffNote]). Only [start], from the user's tap, begins it. The
 * checks come first, then the old agent is stopped, the files are synced, and the new chat and the old one's mark are
 * stored in one step, so a failure, or Android ending Locus, anywhere before leaves the old chat as it was.
 */
@Singleton
class AgentMoves @Inject constructor(
    private val external: ExternalAgents,
    private val settings: SettingsRepository,
    private val projects: ProjectRepository,
    private val vault: SecretStore,
    private val remote: RemoteExecution,
    private val ssh: SshService,
    private val busy: ExternalRuns,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    /** What the user picked: where to, the [note] as they left it, and the risks they said yes to. */
    data class Request(
        val place: AgentPlace,
        val note: String,
        /** After [MoveProblem.OldAway]. */
        val oldMayRun: Boolean = false,
        /** After [MoveProblem.Files]. */
        val filesDiffer: Boolean = false,
    )

    private val _runs = MutableStateFlow<Map<String, MoveRun>>(emptyMap())
    private val jobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /** By the old chat's id. */
    val runs: StateFlow<Map<String, MoveRun>> = _runs.asStateFlow()

    /** The note and the files for chat [chatId] going on at [place]. Throws when the vault can't be read: no note goes out unchecked. */
    suspend fun plan(chatId: String, place: AgentPlace): MovePlan? {
        val session = external.open(chatId) ?: return null
        val s = settings.current()
        val at = targetOf(session, s, place)
        val transcript = session.state.value.transcript
        val note = HandoffNote.of(session.spec.name, transcript, at.from, at.to, scrubber())
        val scan = if (at.files == MoveFiles.SYNC_UP) remote.staysOnPhone(at.phoneFolder.orEmpty()) else null
        return MovePlan(
            note, at.files, scan?.secrets.orEmpty(), scan?.let { it.stays + it.tooLarge }.orEmpty(),
            if (at.files == MoveFiles.NONE) HandoffNote.changed(transcript.items, session.where.cwd) else emptyList(),
        )
    }

    /** Takes saved keys out of a note. While the vault is closed there are none to look for, so it throws instead. */
    private suspend fun scrubber(): SecretScrubber {
        vault.requireOpen()
        return SecretScrubber(vault.valuesForScrubbing())
    }

    private suspend fun targetOf(session: ExternalAgentSession, s: AppSettings, place: AgentPlace): MoveTarget {
        val project = projects.get(external.handover.projectOf(session.chatId))
        val cwd = place.sessionFolder(s, project?.id, project?.folder)
        val old = session.where as? ExternalWhere.Ssh
        if (place.hostId == old?.hostId && cwd == session.where.cwd) throw AgentRefusedException("The chat is there already.")
        val alias = place.hostId?.let { id -> s.sshHosts.firstOrNull { it.id == id }?.alias ?: throw AgentRefusedException("That machine isn't in Settings → SSH machines any more.") }
        val files = filesFor(project?.let { s.projectRemotes[it.id] }, old, place, cwd)
        return MoveTarget(HandoffNote.Place(session.where.cwd, old?.hostLabel?.ifEmpty { "a removed computer" }), HandoffNote.Place(cwd, alias), project?.id, project?.folder, files)
    }

    /** Chat [chatId] goes on as [request] says. Only ever from the user's tap. It runs on when its screen closes; one at a time for a chat. */
    fun start(chatId: String, request: Request) {
        if (_runs.value[chatId]?.running == true) return
        _runs.update { it + (chatId to MoveRun(request, MoveRun.Step.CHECKING)) }
        val key = busyKey(chatId)
        busy.busy(key, true)
        jobs[chatId] = scope.launch {
            val done = runCatching { move(chatId, request) { step -> _runs.update { it + (chatId to MoveRun(request, step)) } } }
            busy.busy(key, false)
            val failed = done.exceptionOrNull()
            _runs.update { all ->
                val run = all[chatId]
                if (run == null || failed is CancellationException) all - chatId else all + (chatId to run.copy(problem = failed?.let(::problemOf), chatId = done.getOrNull()))
            }
            if (failed is CancellationException) throw failed
        }
    }

    /** Stops the move of [chatId]: the old chat stays as it is. What was copied by then stays where it is. */
    fun cancel(chatId: String) {
        jobs[chatId]?.cancel()
    }

    /** The user has seen how it ended. */
    fun seen(chatId: String) = _runs.update { all -> if (all[chatId]?.running == true) all else all - chatId }

    private suspend fun move(chatId: String, request: Request, step: (MoveRun.Step) -> Unit): String {
        val session = external.open(chatId) ?: throw ToolException("The chat is gone.")
        val at = targetOf(session, settings.current(), request.place)
        val note = HandoffNote.cleaned(request.note, scrubber())
        val unready = MoveProblem.Sending.takeIf { session.sends.busy } ?: notReady(session.spec, request.place, at)
        val away = if (unready == null) oldAway(session) else null
        val problem = unready ?: away?.let { MoveProblem.OldAway(it) }?.takeIf { !request.oldMayRun }
        if (problem != null) throw Stopped(problem)
        step(MoveRun.Step.STOPPING)
        var stored = false
        try {
            val gone = stopOld(session, known = away != null, request)
            step(MoveRun.Step.FILES)
            sync(at, request)
            step(MoveRun.Step.SWITCHING)
            // From here it's one write: a Cancel that comes now is too late, and says so by the new chat opening.
            return withContext(NonCancellable) {
                external.handover.store(session, request.place, note, mayStillRun = !gone) { stored = true }
            }
        } finally {
            if (!stored) withContext(NonCancellable) { session.move.ended() }
        }
    }

    /** What keeps the chat from going on at [place]: the agent isn't there or signed in, or its folder is gone; null when nothing does. */
    private suspend fun notReady(spec: ExternalAgentSpec, place: AgentPlace, at: MoveTarget): MoveProblem? {
        val host = place.hostId ?: return MoveProblem.NotReady.takeIf { external.statuses.first()[spec.id] !in PHONE_READY }
        // With commands there denied Locus can't look; the agent itself says it when its session opens.
        return if (MachineAgents.allowed(settings.current(), at.projectId)) notReadyOn(spec, host, at) else null
    }

    private suspend fun notReadyOn(spec: ExternalAgentSpec, host: String, at: MoveTarget): MoveProblem? {
        external.machines.check(spec.id, host, at.projectId, force = true)?.join()
        // One already running when this asked: its answer.
        val state = external.machines.states.map { it[MachineAgent(spec.id, host)] }.first { it?.checking != true }
        return when (state?.status) {
            MachineAgentState.Status.UNREACHABLE, MachineAgentState.Status.REFUSED -> MoveProblem.Target(state.message)
            null, MachineAgentState.Status.NOT_INSTALLED, MachineAgentState.Status.NEEDS_SIGN_IN -> MoveProblem.NotReady
            else -> {
                val look = "[ -d ${dev.locus.core.data.mcp.LocalLaunch.shellQuote(at.to.cwd)} ]"
                val there = ssh.withClient(host) { client, h -> MachineShell.exitCode(ssh, client, h, look, FOLDER_MS) }
                MoveProblem.Target(null).takeIf { there == 1 }
            }
        }
    }

    /** Why the machine the chat's agent is on can't be asked; null when it can, or the agent is on the phone. */
    private suspend fun oldAway(session: ExternalAgentSession): String? {
        val old = session.where as? ExternalWhere.Ssh ?: return null
        return try {
            ssh.withClient(old.hostId) { _, _ -> }
            null
        } catch (e: ToolException) {
            e.message.orEmpty()
        } catch (e: java.io.IOException) {
            e.message.orEmpty()
        }
    }

    /** The old agent is stopped and nothing of it runs any more; false when its machine can't say ([known], or it went meanwhile) and the user goes on. */
    private suspend fun stopOld(session: ExternalAgentSession, known: Boolean, request: Request): Boolean {
        val asked = runCatching { session.move.stop() }
        val cannotSay = asked.exceptionOrNull()
        if (cannotSay is CancellationException) throw cannotSay
        val problem = when {
            cannotSay is SendsGoing -> MoveProblem.Sending
            cannotSay != null -> MoveProblem.OldAway(cannotSay.message.orEmpty()).takeIf { !request.oldMayRun }
            asked.getOrNull() == false -> MoveProblem.StillThere.takeIf { !known }
            else -> null
        }
        if (problem != null) throw Stopped(problem)
        return asked.getOrNull() == true
    }

    private suspend fun sync(at: MoveTarget, request: Request) {
        if (at.files == MoveFiles.NONE) return
        val up = at.files == MoveFiles.SYNC_UP
        val report: SyncReport = remote.syncOnce(at.projectId.orEmpty(), at.phoneFolder.orEmpty(), up)
        val conflicts = (report.conflicts + report.changedOnBoth + report.keptOnMachine).distinct()
        val left = (report.blocked + report.refused).distinct()
        if (!request.filesDiffer && (conflicts.isNotEmpty() || left.isNotEmpty())) throw Stopped(MoveProblem.Files(conflicts, left, up))
    }

    companion object {
        private const val FOLDER_MS = 15_000L

        /** Chat [chatId]'s move in [ExternalRuns.active] while it runs. */
        fun busyKey(chatId: String) = "move:$chatId"

        /** The states an agent on the phone can start a chat in. */
        val PHONE_READY = setOf(
            AgentPhoneStatus.INSTALLED, AgentPhoneStatus.CHECKING_SIGN_IN, AgentPhoneStatus.READY, AgentPhoneStatus.READY_NO_SIGN_IN, AgentPhoneStatus.RUNNING,
        )
    }
}

/** Where a chat goes on: both places as the note names them, its project and that one's folder on the phone, and how the files get there. */
private class MoveTarget(val from: HandoffNote.Place, val to: HandoffNote.Place, val projectId: String?, val phoneFolder: String?, val files: MoveFiles)

private class Stopped(val problem: MoveProblem) : Exception()

private fun problemOf(e: Throwable): MoveProblem = when (e) {
    is Stopped -> e.problem
    is AgentRefusedException -> MoveProblem.Target(e.message)
    else -> MoveProblem.Failed(e.message.orEmpty())
}

/** The project's sync carries the files only between the phone and the folder it's linked to ([link]). */
private fun filesFor(link: ProjectRemote?, old: ExternalWhere.Ssh?, place: AgentPlace, cwd: String): MoveFiles = when {
    link == null -> MoveFiles.NONE
    old == null && place.hostId == link.hostId && cwd == link.folder -> MoveFiles.SYNC_UP
    place.hostId == null && old?.hostId == link.hostId && old.cwd == link.folder -> MoveFiles.SYNC_DOWN
    else -> MoveFiles.NONE
}
