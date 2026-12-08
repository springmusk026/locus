package dev.locus.feature.chat.agents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.Project
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** An agent on the Agents screen: what it is and how it stands in Locus's Linux. */
data class AgentRow(val spec: ExternalAgentSpec, val status: AgentPhoneStatus)

/** A machine a project is linked to (docs/design/remote-execution.md), where its agents can run over SSH. */
data class AgentMachine(val hostId: String, val alias: String, val folder: String)

/** A recent external-agent chat. [machine] null: on the phone. */
data class AgentChatRow(
    val id: String,
    val title: String,
    val agentId: String,
    val agentName: String,
    val machine: String?,
    val projectName: String?,
    val updatedAt: Long,
)

data class AgentsUiState(
    val agents: List<AgentRow> = emptyList(),
    val chats: List<AgentChatRow> = emptyList(),
    val projects: List<Project> = emptyList(),
    /** Each project's linked machine, by project id. */
    val machines: Map<String, AgentMachine> = emptyMap(),
    /** The user has read what an external agent chat is (shown once, before the first). */
    val explained: Boolean = true,
    val loaded: Boolean = false,
)

/** The Agents screen (docs/design/external-agents.md, "The screens"). */
// One small function per user action on the screen (install, sign in and out, custom agents); each only forwards to
// [ExternalAgents], so grouping them elsewhere would add a layer without removing any.
@Suppress("TooManyFunctions")
@HiltViewModel
class AgentsViewModel @Inject constructor(
    private val external: ExternalAgents,
    projects: ProjectRepository,
    private val settings: SettingsRepository,
) : ViewModel() {
    val state: StateFlow<AgentsUiState> = combine(
        combine(external.agents, external.statuses, ::Pair),
        external.chats,
        projects.all,
        settings.settings,
    ) { (agents, statuses), chats, projectList, s ->
        // Chats with an agent no longer listed (Gemini CLI) keep its name.
        val names = (AgentCatalog.legacy + agents).associate { it.id to it.name }
        val hosts = s.sshHosts.associateBy { it.id }
        val projectNames = projectList.associate { it.id to it.name }
        AgentsUiState(
            agents = agents.map { AgentRow(it, statuses[it.id] ?: AgentPhoneStatus.CHECKING) },
            chats = chats.map { c ->
                AgentChatRow(c.id, c.title, c.agentId, names[c.agentId] ?: c.agentId, c.hostId?.let { hosts[it]?.alias ?: it }, c.projectId?.let(projectNames::get), c.updatedAt)
            },
            projects = projectList,
            machines = s.projectRemotes.mapNotNull { (projectId, remote) ->
                hosts[remote.hostId]?.let { projectId to AgentMachine(remote.hostId, it.alias, remote.folder) }
            }.toMap(),
            explained = s.externalAgentsExplained,
            loaded = true,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AgentsUiState())

    val install: StateFlow<AgentInstall?> = external.install

    /** The sign-in running in Locus's Linux, if any (docs/design/external-agents.md, "Signing in"). */
    val signIn: StateFlow<AgentSignIn?> = external.signIns.current

    /** A sign-out that just finished: the agent's name and whether it worked, for a message. */
    private val _signedOut = MutableStateFlow<Pair<String, Boolean>?>(null)
    val signedOut: StateFlow<Pair<String, Boolean>?> = _signedOut

    /** A chat being created: Start is pressed once. */
    private val _starting = MutableStateFlow(false)
    val starting: StateFlow<Boolean> = _starting

    // No refresh here: the screen asks for one each time it shows (LifecycleResumeEffect in AgentsRoute), the first time included.

    fun refresh() = external.refresh()

    fun startSignIn(agentId: String) = external.signIn(agentId)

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

    /** Creates a chat with [agentId] in [projectId]'s folder (null: the whole workspace), on [hostId] or the phone; then [open]. */
    fun start(agentId: String, projectId: String?, hostId: String?, open: (String) -> Unit) {
        if (_starting.value) return
        _starting.value = true
        viewModelScope.launch {
            try {
                open(external.create(agentId, projectId, hostId))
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

    fun delete(chatId: String) {
        viewModelScope.launch { external.delete(chatId) }
    }
}
