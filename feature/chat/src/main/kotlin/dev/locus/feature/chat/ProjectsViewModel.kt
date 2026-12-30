package dev.locus.feature.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.designsystem.UiText
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.model.Conversation
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Project
import dev.locus.core.model.ProjectPolicy
import dev.locus.core.model.ToolPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A project in the list: how many chats it has and when one was last active. */
/** [modelLabel] names the model the project uses, or says it uses the default one. */
data class ProjectRow(val project: Project, val chats: Int, val lastActive: Long?, val modelLabel: UiText = UiText.Res(R.string.chat_projects_default_model))

/** The Projects screen: every project with its chats, and creating one. See docs/design/projects.md. */
@HiltViewModel
class ProjectsViewModel @Inject constructor(
    private val projects: ProjectRepository,
    private val conversations: ConversationRepository,
    settings: SettingsRepository,
    /** Lock Locus and locked chats; null in tests that don't need it (nothing is hidden then). */
    appLock: dev.locus.core.data.lock.AppLock? = null,
    /** What the project's chats are doing now; null in tests that don't need it. */
    runner: dev.locus.core.data.agent.AgentRunner? = null,
    external: dev.locus.core.data.acp.ExternalAgents? = null,
) : ViewModel() {
    /** Which chats work or wait for the user, as Home's rows show it, coding agents' too. */
    internal val runs: StateFlow<Map<String, RowRun>> = withAgentRuns(rowRuns(runner?.states ?: flowOf(emptyMap())), external?.activity ?: flowOf(emptyMap()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Locked chats this session hasn't unlocked are listed as "Locked chat" (docs/design/app-lock.md). */
    val lock: StateFlow<dev.locus.core.model.AppLockStatus?> = appLock?.status ?: kotlinx.coroutines.flow.MutableStateFlow(null)

    // Agent chats count and list with the project's other chats (docs/design/unified-agent-chats.md).
    val rows: StateFlow<List<ProjectRow>?> = combine(projects.all, conversations.listed, conversations.listedEmptyIds, settings.settings) { list, chats, empty, s ->
        list.map { p ->
            val mine = chats.filter { it.projectId == p.id && it.id !in empty }
            val provider = s.providers.firstOrNull { it.id == p.providerId }
            val label = if (provider == null) UiText.Res(R.string.chat_projects_default_model) else UiText.Plain("${provider.name} · ${dev.locus.core.model.ModelNames.display(p.model ?: provider.model)}")
            ProjectRow(p, mine.size, mine.maxOfOrNull { it.updatedAt }, label)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** A project's chats, agent chats included, newest first, without empty ones. */
    fun chats(projectId: String): StateFlow<List<Conversation>> = combine(conversations.listed, conversations.listedEmptyIds) { chats, empty ->
        chats.filter { it.projectId == projectId && it.id !in empty }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The agent of each agent chat, by chat id, for its logo and name in the project's list. */
    val agents: StateFlow<Map<String, RowAgent>> = combine(conversations.agentOfChat, settings.settings) { byChat, s ->
        byChat.mapValues { (_, agentId) -> rowAgent(agentId, s.customAgents) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Starts a chat in [projectId] with its default model, then opens it. */
    fun newChat(projectId: String, onCreated: (String) -> Unit) = viewModelScope.launch {
        val chat = conversations.create(null, projectId)
        onCreated(chat.id)
    }
}

/** One permission row in the project editor. */
data class ProjectToolRow(
    val name: String,
    val description: String,
    /** The global policy (the user's setting or the tool's default). */
    val global: ToolPolicy,
    /** The project's own setting, or null for "same as everywhere". */
    val own: ToolPolicy?,
    /** What applies in the project's chats. */
    val effective: ToolPolicy,
    /**
     * In a project whose commands run on an SSH machine: the SSH tool this one's calls count as there
     * ([dev.locus.core.model.RemoteRouting]), whose policy also applies (#574). Null otherwise.
     */
    val machineTool: String? = null,
)

/** A connector in the editor's allow-list. */
data class ProjectConnectorRow(val id: String, val name: String, val allowed: Boolean)

data class ProjectEditorState(
    val loading: Boolean = true,
    /** Null while creating a new project. */
    val project: Project? = null,
    val name: String = "",
    val folder: String = "",
    val instructions: String = "",
    val memoryScope: MemoryScope = MemoryScope.PROJECT_AND_GLOBAL,
    val providerId: String? = null,
    val model: String = "",
    val helperProviderId: String? = null,
    val helperModel: String = "",
    val providers: List<Pair<String, String>> = emptyList(),
    val tools: List<ProjectToolRow> = emptyList(),
    val connectors: List<ProjectConnectorRow> = emptyList(),
    /** Null: every connector is allowed. */
    val allowedConnectors: Set<String>? = null,
    val error: UiText? = null,
    val saved: Boolean = false,
    /** The machine the project runs on (docs/design/remote-execution.md), or null for the phone. */
    /** The machine's name, or ours when it was since removed. */
    val remoteAlias: UiText? = null,
    val remoteFolder: String? = null,
    /** Machines it could run on: those with a confirmed host key. */
    val remoteHosts: List<RemoteHostRow> = emptyList(),
    /** The "Where commands run" sheet's step, or null when it's closed. */
    val remoteSheet: RemoteSheetStep? = null,
    /** A new project is being saved so a machine can be chosen for it (its folder must exist to be copied). */
    val savingForRemote: Boolean = false,
    /** The project's rules (docs/design/rules.md): how many, and how many are suspended. */
    val rulesCount: Int = 0,
    val rulesSuspended: Int = 0,
    /** "Snapshot before shell commands" (docs/design/shell-snapshots.md); saved as it changes. */
    val shellSnapshots: Boolean = false,
    /** Which backup models the project's chats may use (docs/design/fallbacks.md, "Per project and chat"); saved as it changes. */
    val backupUse: dev.locus.core.model.BackupUse = dev.locus.core.model.BackupUse.LIST,
    /** No backup model is set up in Settings → Models: the row says so. */
    val noBackups: Boolean = true,
    /** The fields Save stores, as last loaded or saved; null while loading. */
    val savedFields: ProjectFields? = null,
) {
    val isNew: Boolean get() = project == null

    /** The fields Save stores, as they are now. */
    val fields: ProjectFields get() = ProjectFields(name, folder, instructions, memoryScope, providerId, model, helperProviderId, helperModel)

    /**
     * Name, folder, instructions, memory or models changed since loading or the last Save (#554). Permissions,
     * the machine and snapshots save as they change, so they never count.
     */
    val unsaved: Boolean get() = savedFields != null && fields != savedFields
}

/** What the project editor's Save stores together (the rest saves as it changes). */
data class ProjectFields(
    val name: String,
    val folder: String,
    val instructions: String,
    val memoryScope: MemoryScope,
    val providerId: String?,
    val model: String,
    val helperProviderId: String?,
    val helperModel: String,
)

/**
 * Creates or edits a project. Name, models, instructions and memory scope are saved together;
 * permissions are saved as they change, into the sealed settings.
 */
@HiltViewModel(assistedFactory = ProjectEditorViewModel.Factory::class)
class ProjectEditorViewModel @AssistedInject constructor(
    @Assisted private val projectId: String?,
    private val projects: ProjectRepository,
    private val settings: SettingsRepository,
    private val tools: ToolCatalog,
    private val library: LibraryRepository,
    private val remote: dev.locus.core.data.remote.RemoteExecution,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(projectId: String?): ProjectEditorViewModel
    }

    private val _state = MutableStateFlow(ProjectEditorState())
    val state: StateFlow<ProjectEditorState> = _state

    /** The project's id: [projectId], or the new project's once it's been saved. */
    private val currentId = MutableStateFlow(projectId)

    init {
        viewModelScope.launch {
            val project = projects.get(projectId)
            val s = settings.current()
            val instructions = project?.let { projects.instructions(it.id) }.orEmpty()
            // An update, not a read-then-write: the settings collector below may fill in where commands
            // run at the same moment, on another thread when this resumes off the main one.
            _state.update { st ->
                st.copy(
                    loading = false,
                    project = project,
                    name = project?.name.orEmpty(),
                    folder = project?.folder.orEmpty(),
                    instructions = instructions,
                    memoryScope = project?.memoryScope ?: MemoryScope.PROJECT_AND_GLOBAL,
                    providerId = project?.providerId,
                    model = project?.model.orEmpty(),
                    helperProviderId = project?.helperProviderId,
                    helperModel = project?.helperModel.orEmpty(),
                    providers = s.providers.map { it.id to it.name },
                ).let { loaded -> loaded.copy(savedFields = loaded.fields) }
            }
            refreshPermissions()
        }
        viewModelScope.launch {
            combine(settings.settings, currentId, ::Pair).collect { (s, current) ->
                val linked = current?.let { s.projectRemotes[it] }
                _state.update { st ->
                    st.copy(
                        remoteAlias = linked?.let { r -> s.sshHosts.firstOrNull { it.id == r.hostId }?.alias?.let(UiText::Plain) ?: UiText.Res(R.string.chat_remote_removed_machine) },
                        remoteFolder = linked?.folder,
                        rulesCount = current?.let { s.projectRules[it]?.size } ?: 0,
                        rulesSuspended = current?.let { s.projectRules[it]?.count { r -> r.suspended } } ?: 0,
                        remoteHosts = s.sshHosts.filter { it.fingerprint.isNotBlank() }.map { RemoteHostRow(it.id, it.alias, "${it.user}@${it.host}:${it.port}") },
                        shellSnapshots = current != null && current in s.shellSnapshotProjects,
                        backupUse = dev.locus.core.model.BackupRules.ofProject(s, current),
                        noBackups = s.fallbackModels.none { ref -> s.providers.any { it.id == ref.providerId } },
                    )
                }
                // Linked or unlinked: what the routed tools get changes with it (#574).
                if (_state.value.tools.isNotEmpty() && _state.value.tools.any { it.machineTool != null } != (linked != null)) refreshPermissions()
            }
        }
    }

    /**
     * Turns "Snapshot before shell commands" on or off for the saved project (docs/design/shell-snapshots.md).
     * Saved at once, like the permissions; the switch follows the settings, so it shows what was saved.
     */
    fun setShellSnapshots(enabled: Boolean) {
        val id = currentId.value ?: return
        viewModelScope.launch { settings.setShellSnapshots(id, enabled) }
    }

    /** Which backup models the saved project's chats may use; saved at once, and the row follows the settings. */
    fun setBackupUse(use: dev.locus.core.model.BackupUse) {
        val id = currentId.value ?: return
        viewModelScope.launch { settings.setProjectBackupUse(id, use) }
    }

    // Where commands run (docs/design/remote-execution.md): explicit, preview-first opt-in per project.

    /**
     * Opens "Where commands run". A new project is saved first (with what's filled in, checked as Save
     * checks it): linking copies its folder, so the folder has to exist. The editor then stays open on
     * the saved project, with the sheet over it.
     */
    fun openRemoteSheet() {
        if (currentId.value != null) return setSheet(RemoteSheetStep.Choose)
        if (_state.value.savingForRemote) return
        _state.update { it.copy(savingForRemote = true) }
        viewModelScope.launch {
            val saved = persist()
            _state.update { it.copy(savingForRemote = false) }
            if (saved != null) {
                refreshPermissions()
                setSheet(RemoteSheetStep.Choose)
            }
        }
    }

    fun closeRemoteSheet() {
        if (_state.value.remoteSheet !is RemoteSheetStep.Linking) setSheet(null)
    }

    private fun setSheet(step: RemoteSheetStep?) {
        _state.update { it.copy(remoteSheet = step) }
    }

    fun choosePhone() = setSheet(_state.value.remoteAlias?.let { RemoteSheetStep.Unlink(it) })

    fun unlink() = viewModelScope.launch {
        currentId.value?.let { remote.unlink(it) }
        setSheet(null)
    }

    /** Looks up the machine's home folder to offer `~/locus/<project folder>`. */
    fun chooseHost(host: RemoteHostRow) = viewModelScope.launch {
        val folder = _state.value.folder
        setSheet(RemoteSheetStep.Folder(host.id, host.alias, "", loading = true))
        val step = try {
            RemoteSheetStep.Folder(host.id, host.alias, dev.locus.core.model.ProjectRemote.defaultFolder(remote.home(host.id), folder), loading = false)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            RemoteSheetStep.Folder(
                host.id, host.alias, "~/locus/" + folder.substringAfterLast('/'), loading = false,
                error = UiText.Res(R.string.chat_remote_error_reach, host.alias, e.message.orEmpty()),
                notWritable = saysNotWritable(e.message),
            )
        }
        if (_state.value.remoteSheet is RemoteSheetStep.Folder) setSheet(step)
    }

    fun setRemoteFolder(value: String) {
        val step = _state.value.remoteSheet as? RemoteSheetStep.Folder ?: return
        setSheet(step.copy(folder = value, error = null, notWritable = false))
    }

    fun previewRemote() = viewModelScope.launch {
        val step = _state.value.remoteSheet as? RemoteSheetStep.Folder ?: return@launch
        setSheet(step.copy(loading = true, error = null, notWritable = false))
        try {
            val preview = remote.preview(_state.value.folder, step.hostId, step.folder)
            setSheet(RemoteSheetStep.Preview(step.hostId, preview))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            setSheet(step.copy(loading = false, error = e.message?.let(UiText::Plain) ?: UiText.Res(R.string.chat_remote_error_list), notWritable = saysNotWritable(e.message)))
        }
    }

    private var linking: kotlinx.coroutines.Job? = null

    fun linkRemote() {
        linking = viewModelScope.launch { link() }
    }

    /**
     * Stops the first copy. The link is saved only once that copy finishes, so the project stays on this
     * phone; files already copied stay on the machine.
     */
    fun cancelLink() {
        if (_state.value.remoteSheet !is RemoteSheetStep.Linking) return
        linking?.cancel()
        linking = null
        setSheet(null)
    }

    private suspend fun link() {
        val id = currentId.value ?: return
        val step = _state.value.remoteSheet as? RemoteSheetStep.Preview ?: return
        val alias = step.preview.alias
        setSheet(RemoteSheetStep.Linking(alias, 0, step.preview.upload.size))
        val job = kotlinx.coroutines.currentCoroutineContext()
        try {
            remote.link(id, _state.value.folder, step.hostId, step.preview.folder) { done, total ->
                // The copy runs file by file on an IO thread; Cancel takes effect at the next file.
                job.ensureActive()
                _state.update { it.copy(remoteSheet = RemoteSheetStep.Linking(alias, done, total)) }
            }
            setSheet(null)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            job.ensureActive() // cancelled, and the copy wrapped it in its own error: the sheet stays closed
            setSheet(
                RemoteSheetStep.Folder(
                    step.hostId, alias, step.preview.folder, loading = false,
                    error = UiText.Res(R.string.chat_remote_error_link, e.message.orEmpty()),
                    notWritable = saysNotWritable(e.message),
                ),
            )
        }
    }

    private suspend fun refreshPermissions() {
        val s = settings.current()
        val policy = currentId.value?.let { s.projectPolicies[it] } ?: ProjectPolicy()
        val id = currentId.value
        val linked = id != null && id in s.projectRemotes
        val rows = tools.registry.all.map { t ->
            val global = tools.policy(t, s)
            // What the project's chats really get: the overlay, and on a linked machine the SSH tool's policy too.
            val effective = if (id == null) policy.effective(t.spec.name, global) else tools.policy(t, s, id)
            val machineTool = dev.locus.core.model.RemoteRouting.COUNTERPARTS[t.spec.name]?.takeIf { linked }
            ProjectToolRow(t.spec.name, t.spec.description, global, policy.toolPolicies[t.spec.name], effective, machineTool)
        }
        val connectors = library.library.first().connectors.filter { !it.draft }.map { e ->
            ProjectConnectorRow(e.connector.id, e.connector.name.ifBlank { e.connector.id }, policy.allowsConnector(e.connector.id))
        }
        _state.update { it.copy(tools = rows, connectors = connectors, allowedConnectors = policy.allowedConnectors) }
    }

    fun setName(v: String) = edit { copy(name = v) }
    fun setFolder(v: String) = edit { copy(folder = v) }
    fun setInstructions(v: String) = edit { copy(instructions = v) }
    fun setMemoryScope(v: MemoryScope) = edit { copy(memoryScope = v) }
    fun setModel(providerId: String?, model: String) = edit { copy(providerId = providerId, model = model) }
    fun setHelper(providerId: String?, model: String) = edit { copy(helperProviderId = providerId, helperModel = model) }

    /** Applies a field edit; any earlier error goes away once the user changes something. */
    private fun edit(change: ProjectEditorState.() -> ProjectEditorState) {
        _state.update { it.copy(error = null).change() }
    }

    private fun fail(message: UiText) {
        _state.update { it.copy(error = message) }
    }

    /** Saves and reports the project's id; a new project gets its folder now. */
    fun save(onSaved: (String) -> Unit) = viewModelScope.launch {
        persist()?.let(onSaved)
    }

    /** Saves the editor's fields; null (with the reason shown) when they can't be saved. */
    private suspend fun persist(): String? {
        val st = _state.value
        val name = st.name.trim()
        if (name.isEmpty()) return null.also { fail(UiText.Res(R.string.chat_projecteditor_error_name)) }
        val created = st.project == null
        val base = st.project ?: run {
            val folder = st.folder.trim().ifEmpty { ProjectPolicy.defaultFolder(name) }
            if (ProjectPolicy.cleanFolder(folder) == null) return null.also { fail(UiText.Res(R.string.chat_projecteditor_error_folder)) }
            projects.create(name, folder, st.instructions, st.memoryScope)
                ?: return null.also { fail(UiText.Res(R.string.chat_projecteditor_error_taken)) }
        }
        val updated = base.copy(
            name = name, providerId = st.providerId, model = st.model.takeIf { st.providerId != null },
            helperProviderId = st.helperProviderId, helperModel = st.helperModel.takeIf { st.helperProviderId != null },
            memoryScope = st.memoryScope,
        )
        projects.update(updated)
        if (!created) projects.setInstructions(base.id, st.instructions)
        currentId.value = base.id
        // A new project is now an existing one: its folder is fixed and its permissions can be set.
        _state.update { it.copy(saved = true, project = updated, folder = base.folder).let { s -> s.copy(savedFields = s.fields) } }
        return base.id
    }

    /**
     * Sets [tool]'s policy in this project; null goes back to the global one. Ask and Deny only narrow.
     * Allow is a widening: it's only applied when [widen] is true, which the screen sets after the user
     * confirms.
     */
    fun setToolPolicy(tool: String, policy: ToolPolicy?, widen: Boolean = false) = updatePolicy { p ->
        when {
            policy == null -> p.copy(toolPolicies = p.toolPolicies - tool, widened = p.widened - tool)
            policy == ToolPolicy.ALLOW && !widen -> p
            else -> p.copy(toolPolicies = p.toolPolicies + (tool to policy), widened = if (widen) p.widened + tool else p.widened - tool)
        }
    }

    /** Allows or blocks one connector; the first change turns "every connector" into an explicit list. */
    fun setConnectorAllowed(id: String, allowed: Boolean) = updatePolicy { p ->
        val all = _state.value.connectors.map { it.id }.toSet()
        val current = p.allowedConnectors ?: all
        val next = if (allowed) current + id else current - id
        p.copy(allowedConnectors = if (next.containsAll(all)) null else next)
    }

    private fun updatePolicy(change: (ProjectPolicy) -> ProjectPolicy) = viewModelScope.launch {
        val id = currentId.value ?: return@launch
        projects.setPolicy(id, change(projects.policy(id)))
        refreshPermissions()
    }

    /** Deletes the project; its chats and files stay. */
    fun delete(onDeleted: () -> Unit) = viewModelScope.launch {
        currentId.value?.let { projects.delete(it) }
        onDeleted()
    }
}

