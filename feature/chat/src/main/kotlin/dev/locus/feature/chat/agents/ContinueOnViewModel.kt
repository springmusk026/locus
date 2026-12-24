package dev.locus.feature.chat.agents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentMoves
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.MachineAgents
import dev.locus.core.data.acp.MovePlan
import dev.locus.core.data.acp.MoveRun
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Where a chat can go on, and where it is now ([current]). */
internal data class ContinuePlaces(
    val row: AgentRow,
    val where: AgentWhere,
    val options: PlaceOptions,
    val projectId: String?,
    val current: AgentPlace,
    /** Commands on SSH machines are denied here, so Locus can't look at the agent there. */
    val denied: Boolean,
) {
    /** The picker opens on a place that isn't [current]: the phone, else the project's machine, else the only one. */
    val suggested: AgentPlace?
        get() = when {
            current.hostId != null && phoneReady(row) -> AgentPlace.PHONE
            else -> where.machines.filter { it.hostId != current.hostId }.let { others -> others.firstOrNull { it.folder != null } ?: others.singleOrNull() }?.let { AgentPlace(it.hostId, null) }
        }

    fun isCurrent(choice: PlaceChoice): Boolean =
        choice.hostId == current.hostId && (choice.hostId == null || options.folders(choice.hostId).firstOrNull { it.choice == choice }?.path == current.folder)
}

/** The note and the files for the picked place, or why they couldn't be put together. */
internal sealed interface ContinuePlan {
    data object Loading : ContinuePlan
    data class Ready(val plan: MovePlan) : ContinuePlan
    data class Failed(val message: String) : ContinuePlan
}

/** What the sheets of "Continue on…" show and do, apart from Android, so a test can stand in for it. */
internal interface ContinueModel {
    /** Null until known, and for an agent Locus no longer lists. */
    val places: StateFlow<ContinuePlaces?>
    val run: StateFlow<MoveRun?>
    val plan: StateFlow<ContinuePlan>
    val signIn: StateFlow<AgentSignIn?>

    /** The install running on the phone, and the one on a machine. */
    val phoneInstall: StateFlow<AgentInstall?>
    val machineInstall: StateFlow<AgentInstall?>

    /** The note and files for [place], made anew: another place ([fresh]), or the chat went on meanwhile. */
    fun plan(place: AgentPlace, fresh: Boolean)
    fun check(hostId: String)
    fun install(hostId: String?)
    fun cancelInstall(hostId: String?)
    fun dismissInstall(hostId: String?)

    /** The sign-in's answers, as on the Agents screen. */
    fun signInActions(hostId: String?, close: () -> Unit, onTerminal: (String) -> Unit): SignInActions

    /** The user pressed Continue there: only this starts it. */
    fun start(request: AgentMoves.Request)
    fun cancel()
    fun seen()
}

/** "Continue on…" of chat [chatId] (docs/design/external-agents.md); the move itself is [AgentMoves]'. */
// One small function per action of the sheets; each only forwards, as in [AgentsViewModel].
@Suppress("TooManyFunctions")
@HiltViewModel(assistedFactory = ContinueOnViewModel.Factory::class)
internal class ContinueOnViewModel @AssistedInject constructor(
    @Assisted private val chatId: String,
    private val external: ExternalAgents,
    private val moves: AgentMoves,
    projects: ProjectRepository,
    settings: SettingsRepository,
) : ViewModel(), ContinueModel {
    override val places: StateFlow<ContinuePlaces?> = combine(
        combine(external.agents, external.statuses, ::Pair), external.chats, projects.all, settings.settings, external.machines.states,
    ) { (agents, statuses), chats, projectList, s, states ->
        val chat = chats.firstOrNull { it.id == chatId }
        val spec = agents.firstOrNull { it.id == chat?.agentId }
        if (chat == null || spec == null) return@combine null
        val where = agentWhere(s, chats, chat.projectId, states)
        ContinuePlaces(
            AgentRow(spec, statuses[spec.id] ?: AgentPhoneStatus.CHECKING), where, placeOptions(where, projectList.firstOrNull { it.id == chat.projectId }),
            chat.projectId, if (chat.hostId == null) AgentPlace.PHONE else AgentPlace(chat.hostId, chat.cwd), denied = !MachineAgents.allowed(s, chat.projectId),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    override val run: StateFlow<MoveRun?> = moves.runs.map { it[chatId] }.stateIn(viewModelScope, SharingStarted.Eagerly, moves.runs.value[chatId])
    override val phoneInstall: StateFlow<AgentInstall?> = external.install
    override val machineInstall: StateFlow<AgentInstall?> = external.machines.install
    override val signIn: StateFlow<AgentSignIn?> = external.signIns.current

    private val _plan = MutableStateFlow<ContinuePlan>(ContinuePlan.Loading)
    override val plan: StateFlow<ContinuePlan> = _plan.asStateFlow()
    private var planning: Job? = null

    override fun plan(place: AgentPlace, fresh: Boolean) {
        if (fresh) _plan.value = ContinuePlan.Loading
        planning?.cancel()
        planning = viewModelScope.launch {
            val made = runCatching { moves.plan(chatId, place) }
            made.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            _plan.value = made.getOrNull()?.let { ContinuePlan.Ready(it) } ?: ContinuePlan.Failed(made.exceptionOrNull()?.message.orEmpty())
        }
    }

    override fun check(hostId: String) = withAgent { agent, project -> external.machines.check(agent, hostId, project, force = true) }

    override fun install(hostId: String?) = withAgent { agent, project -> if (hostId == null) external.install(agent) else external.machines.install(agent, hostId, project) }

    override fun cancelInstall(hostId: String?) = if (hostId == null) external.cancelInstall() else external.machines.cancelInstall()

    override fun dismissInstall(hostId: String?) = if (hostId == null) external.dismissInstall() else external.machines.dismissInstall()

    override fun signInActions(hostId: String?, close: () -> Unit, onTerminal: (String) -> Unit) = external.signIns.let { signIns ->
        SignInActions(
            onStart = { withAgent { agent, project -> external.signIn(agent, hostId, project) } }, onSubmit = signIns::submit, onAnswer = signIns::answer, onCancel = signIns::cancel,
            onDismiss = { signIns.dismiss(); close() },
            onSignedIn = {
                signIns.dismiss()
                close()
                if (hostId == null) external.refresh() else check(hostId)
            },
            onTerminal = onTerminal,
        )
    }

    private fun withAgent(go: (agentId: String, projectId: String?) -> Unit) {
        places.value?.let { go(it.row.spec.id, it.projectId) }
    }

    override fun start(request: AgentMoves.Request) = moves.start(chatId, request)

    override fun cancel() = moves.cancel(chatId)

    override fun seen() = moves.seen(chatId)

    @AssistedFactory
    interface Factory {
        fun create(chatId: String): ContinueOnViewModel
    }
}
