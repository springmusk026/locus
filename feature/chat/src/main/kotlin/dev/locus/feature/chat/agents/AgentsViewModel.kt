package dev.locus.feature.chat.agents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.MachineAgents
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.Project
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** An agent on the Agents screen: what it is and how it stands in Locus's Linux. */
/**
 * An agent in the lists, with its [status] on the phone. [signedIn]: known to be signed in there, which a running
 * chat ([AgentPhoneStatus.RUNNING]) doesn't change.
 */
data class AgentRow(
    val spec: ExternalAgentSpec,
    val status: AgentPhoneStatus,
    val signedIn: Boolean = status == AgentPhoneStatus.READY,
    /** The version the phone's copy says it is; null: not known. */
    val version: String? = null,
)

/**
 * The chat [create] made, or null. Null with [onRefused] called when [ExternalAgents] refused it
 * ([dev.locus.core.data.acp.AgentRefusedException]: an agent removed meanwhile, or a machine the project is no longer
 * linked to); thrown in a view model's scope that refusal would crash the app. Anything else is thrown as before.
 */
internal suspend fun createdOrNull(onRefused: () -> Unit, create: suspend () -> String?): String? = try {
    create()
} catch (ignored: dev.locus.core.data.acp.AgentRefusedException) {
    onRefused()
    null
}

/** A recent external-agent chat. [machine] null: on the phone; empty: on a machine that was removed. */
data class AgentChatRow(
    val id: String,
    val title: String,
    val agentId: String,
    val agentName: String,
    val machine: String?,
    val projectName: String?,
    val updatedAt: Long,
    /** A locked chat this session hasn't unlocked: [title] is blank. */
    val redacted: Boolean = false,
)

data class AgentsUiState(
    val agents: List<AgentRow> = emptyList(),
    val chats: List<AgentChatRow> = emptyList(),
    val projects: List<Project> = emptyList(),
    /** Each project's linked machine, by project id. */
    val machines: Map<String, AgentMachine> = emptyMap(),
    /** Every machine and where agents ran last, by the project the chat is for (null: none). */
    val where: Map<String?, AgentWhere> = emptyMap(),
    /** The projects (null: outside them) where commands on SSH machines are denied, so Locus sets up nothing there. */
    val deniedIn: Set<String?> = emptySet(),
    /** Each agent's plan quota as known (docs/design/external-agents.md, "Plan quota"), by agent id. */
    val quotas: Map<String, AgentQuotaState> = emptyMap(),
    /** The user has read what an external agent chat is (shown once, before the first). */
    val explained: Boolean = true,
    val loaded: Boolean = false,
) {
    fun whereIn(projectId: String?): AgentWhere = where[projectId] ?: where[null] ?: AgentWhere()
}

/** The Agents screen (docs/design/external-agents.md, "The screens"). */
// One small function per user action on the screen (install, sign in and out, custom agents); each only forwards to
// [ExternalAgents], so grouping them elsewhere would add a layer without removing any.
@Suppress("TooManyFunctions")
@HiltViewModel
class AgentsViewModel @Inject constructor(
    private val external: ExternalAgents,
    projects: ProjectRepository,
    private val settings: SettingsRepository,
    /** Deletes a chat as the chat list does, with everything kept beside it, also when this screen closes meanwhile. */
    private val deletes: dev.locus.feature.chat.StagedChatDeletes,
    /** Which chats are locked: their titles are left out (docs/design/app-lock.md, "Inside Locus"). Null in tests without it. */
    private val appLock: dev.locus.core.data.lock.AppLock? = null,
) : ViewModel() {
    val state: StateFlow<AgentsUiState> = combine(
        combine(external.agents, external.statuses, combine(external.quotas.states, external.machines.states, external.versions.states, ::Triple), ::Triple),
        combine(external.chats, appLock?.status ?: kotlinx.coroutines.flow.flowOf(AppLockStatus()), ::Pair),
        projects.all,
        settings.settings,
        external.signedInAgents,
    ) { (agents, statuses, known), (chats, lock), projectList, s, signedIn ->
        val (quotas, machineStates, versions) = known
        val scopes = listOf<String?>(null) + projectList.map { it.id }
        // Chats with an agent no longer listed (Gemini CLI) keep its name.
        val names = (AgentCatalog.legacy + agents).associate { it.id to it.name }
        val hosts = s.sshHosts.associateBy { it.id }
        val projectNames = projectList.associate { it.id to it.name }
        AgentsUiState(
            agents = agents.map { a ->
                val status = statuses[a.id] ?: AgentPhoneStatus.CHECKING
                AgentRow(a, status, signedIn = status == AgentPhoneStatus.READY || (status == AgentPhoneStatus.RUNNING && a.id in signedIn), versions[a.id])
            },
            chats = chats.map { c ->
                // Until the lock's settings are read, every title stays out.
                val redacted = lock?.redactInApp(c.id) != false
                AgentChatRow(c.id, if (redacted) "" else c.title, c.agentId, names[c.agentId] ?: c.agentId, c.hostId?.let { hosts[it]?.alias.orEmpty() }, c.projectId?.let(projectNames::get), c.updatedAt, redacted)
            },
            projects = projectList,
            machines = s.projectRemotes.mapNotNull { (projectId, remote) ->
                hosts[remote.hostId]?.let { projectId to AgentMachine(remote.hostId, it.alias, remote.folder) }
            }.toMap(),
            where = scopes.associateWith { agentWhere(s, chats, it, machineStates) },
            deniedIn = scopes.filterNotTo(HashSet()) { MachineAgents.allowed(s, it) },
            quotas = quotas,
            explained = s.externalAgentsExplained,
            loaded = true,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AgentsUiState())

    val install: StateFlow<AgentInstall?> = external.install

    /** The install running on a machine, or just ended there. */
    val machineInstall: StateFlow<AgentInstall?> = external.machines.install

    /** Looks at an agent on a machine: only when its sheet is open there. */
    fun checkMachine(at: MachineAgent, projectId: String?, force: Boolean) = external.machines.check(at.agentId, at.hostId, projectId, force)

    fun installOn(at: MachineAgent, projectId: String?) = external.machines.install(at.agentId, at.hostId, projectId)

    fun cancelMachineInstall() = external.machines.cancelInstall()

    fun dismissMachineInstall() = external.machines.dismissInstall()

    /** The sign-in running in Locus's Linux or on a machine, if any (docs/design/external-agents.md, "Signing in"). */
    val signIn: StateFlow<AgentSignIn?> = external.signIns.current

    /** A sign-out that just finished: the agent's name and whether it worked, for a message. */
    private val _signedOut = MutableStateFlow<Pair<String, Boolean>?>(null)
    val signedOut: StateFlow<Pair<String, Boolean>?> = _signedOut

    /** A chat being created: Start is pressed once. */
    private val _starting = MutableStateFlow(false)
    val starting: StateFlow<Boolean> = _starting

    // No refresh here: the screen asks for one each time it shows (LifecycleResumeEffect in AgentsRoute), the first time included.

    fun refresh() = external.refresh()

    fun startSignIn(agentId: String, hostId: String? = null, projectId: String? = null) = external.signIn(agentId, hostId, projectId)

    /** The user's Refresh on an agent's plan: read now, whatever the interval. */
    fun refreshQuota(agentId: String) = external.refreshQuota(agentId, force = true)

    fun submitSignIn(code: String) = external.signIns.submit(code)

    fun answerSignIn(yes: Boolean) = external.signIns.answer(yes)

    fun cancelSignIn() = external.signIns.cancel()

    fun dismissSignIn() = external.signIns.dismiss()

    fun signOut(agentId: String) {
        viewModelScope.launch {
            val name = state.value.agents.firstOrNull { it.spec.id == agentId }?.spec?.name ?: agentId
            _signedOut.value = name to external.signOut(agentId)
        }
    }

    fun signedOutShown() {
        _signedOut.value = null
    }

    fun install(agentId: String) = external.install(agentId)

    fun cancelInstall() = external.cancelInstall()

    fun dismissInstall() = external.dismissInstall()

    fun explained() {
        viewModelScope.launch { if (!settings.current().externalAgentsExplained) settings.setExternalAgentsExplained() }
    }

    /** A start or an earlier session that [ExternalAgents] refused, for a message once; [refusedShown] clears it. */
    private val _refused = MutableStateFlow(false)
    val refused: StateFlow<Boolean> = _refused

    private fun refuse() {
        _refused.value = true
    }

    fun refusedShown() {
        _refused.value = false
    }

    /**
     * Creates a chat with [agentId] in the place and project of [choice]; then [open]. An agent or a machine removed
     * meanwhile, or a project no longer linked to it, opens nothing and [refused] says so.
     */
    internal fun start(agentId: String, choice: PlaceChoice, open: (String) -> Unit) {
        if (_starting.value) return
        _starting.value = true
        viewModelScope.launch {
            try {
                createdOrNull(::refuse) { external.create(agentId, choice.projectId, choice.hostId, folder = choice.folder) }?.let(open)
            } finally {
                _starting.value = false
            }
        }
    }

    /** Adds a custom agent, or changes [id]'s. */
    fun saveCustom(name: String, command: String, id: String? = null) {
        val cleanName = CustomAgent.cleanName(name) ?: return
        val cleanCommand = CustomAgent.cleanCommand(command) ?: return
        viewModelScope.launch {
            settings.putCustomAgent(CustomAgent(id ?: CustomAgent.newId(), cleanName, cleanCommand))
            external.refresh()
        }
    }

    fun removeCustom(id: String) {
        viewModelScope.launch {
            settings.current().customAgents.firstOrNull { it.id == id }?.let { settings.putCustomAgent(it, remove = true) }
        }
    }

    /** The agent's earlier sessions sheet: whose, in which folder, and what it shows; null while closed. */
    internal data class Sessions(val agentId: String, val projectId: String?, val ui: SessionsUi)

    private val _sessions = MutableStateFlow<Sessions?>(null)
    internal val sessions: StateFlow<Sessions?> = _sessions.asStateFlow()

    /**
     * Asks [agentId], started on the phone for it, for its sessions in [projectId]'s folder (null: the whole workspace).
     * The last answer shows meanwhile, when there is one: starting the agent to ask takes seconds.
     */
    fun showSessions(agentId: String, projectId: String?) {
        _sessions.value = Sessions(agentId, projectId, SessionsUi.Loading)
        viewModelScope.launch {
            val cached = external.cachedSessions(agentId, projectId)?.let { external.withoutLockedTitles(it, agentId, null, appLock) }
            _sessions.update { now -> if (now?.agentId == agentId && now.projectId == projectId && now.ui == SessionsUi.Loading) now.copy(ui = SessionsUi.opening(cached)) else now }
            loadSessions(null)
        }
    }

    fun moreSessions() {
        val now = _sessions.value
        val loaded = (now?.ui as? SessionsUi.Loaded)?.takeIf { it.next != null && !it.loadingMore }
        if (now == null || loaded == null) return
        _sessions.value = now.copy(ui = loaded.copy(loadingMore = true))
        loadSessions(loaded.next)
    }

    fun hideSessions() {
        _sessions.value = null
    }

    private fun loadSessions(cursor: String?) {
        val asked = _sessions.value ?: return
        viewModelScope.launch {
            val result = runCatching { external.withoutLockedTitles(external.previousSessions(asked.agentId, asked.projectId, cursor), asked.agentId, null, appLock) }
            result.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
            // An agent that won't start or can't list says why, with Retry; a list from last time stays, saying it's not new.
            // Closed, or opened again for another agent meanwhile: the answer is dropped.
            _sessions.update { now ->
                if (now?.agentId == asked.agentId && now.projectId == asked.projectId) SessionsUi.answered(now.ui, cursor, result)?.let { now.copy(ui = it) } else now
            }
        }
    }

    /**
     * A chat that goes on with [info] (an existing one with that session when there is one); then [open]. An agent removed
     * meanwhile opens nothing and [refused] says so.
     */
    fun openSession(info: AcpSessionInfo, open: (String) -> Unit) {
        val asked = _sessions.value ?: return
        _sessions.value = null
        viewModelScope.launch { createdOrNull(::refuse) { external.openSession(asked.agentId, asked.projectId, null, info.sessionId, info.title) }?.let(open) }
    }

    /** Deletes [chatId]; if it couldn't be deleted, the chat stays and [deleteFailed] says so. */
    fun delete(chatId: String) {
        val going = deletes.deleteDetached(listOf(chatId))
        viewModelScope.launch { if (going.await() == 0) _deleteFailed.trySend(Unit) }
    }

    /** Kept until the screen reads it, so a failure while it was away (a rotation) is still said. */
    private val _deleteFailed = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** A [delete] that failed: the chat is still there, and the screen says so as the chat list does. */
    val deleteFailed: kotlinx.coroutines.flow.Flow<Unit> = _deleteFailed.receiveAsFlow()
}
