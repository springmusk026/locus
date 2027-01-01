package dev.locus.feature.library

import dev.locus.core.ui.McpSignInConsent
import dev.locus.core.model.SettingsDestination
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.mcp.McpTemplate
import dev.locus.core.data.mcp.PendingTool
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.connectors.ConnectionCheck
import dev.locus.core.data.connectors.ConnectorTemplate
import dev.locus.core.data.repository.Library
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.SkillBundle
import dev.locus.core.agent.home.SkillReview
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.repository.SkillClash
import dev.locus.core.designsystem.UiText
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.EngineTextError
import dev.locus.core.ui.userText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface SignInStatus {
    /** [label] is the server's name. */
    data class Working(val label: String) : SignInStatus
    data class Failed(val message: UiText, val retry: () -> Unit) : SignInStatus
}

/** Where a skill import is: fetching, failed, waiting for the user's review, or saved as a draft. */
sealed interface SkillImportStatus {
    data class Working(val label: UiText) : SkillImportStatus
    data class Failed(val message: UiText) : SkillImportStatus
    /**
     * Fetched and checked: the user reads its manifest (and, when [clash] isn't None, how it changes
     * the skill of the same name) and then saves it, renames it, or replaces the one there. [taken]: the names of
     * the skills and drafts there are, read once.
     */
    data class Review(val bundle: SkillBundle, val review: SkillReview, val clash: SkillClash, val taken: Set<String> = emptySet()) : SkillImportStatus {
        /** Why [name] can't be used for this import, or null if it can. */
        fun renameProblem(name: String): UiText? = when {
            !AgentHome.SKILL_NAME.matches(name) -> UiText.Res(R.string.library_skills_rename_invalid)
            name in taken -> UiText.Res(R.string.library_skills_rename_taken)
            else -> null
        }
    }
    data class Imported(val name: String) : SkillImportStatus
}

/**
 * An add sheet's state, a service's or an MCP server's: a test running or its [result], an add running ([adding]),
 * failed ([error]) or done ([added], which closes the sheet).
 */
data class ServiceSetup(
    val testing: Boolean = false,
    val result: ConnectionCheck? = null,
    val adding: Boolean = false,
    val error: UiText? = null,
    val added: Boolean = false,
)

/** A file from a skill, opened for review. [text] is null for binary files. */
data class SkillFileView(val skill: String, val path: String, val size: Int, val text: String?)

sealed interface LibraryUiState {
    data object Loading : LibraryUiState
    data class Ready(val library: Library) : LibraryUiState
    /** Reading the library failed; [retryLoad][LibraryViewModel.retryLoad] tries again. */
    data class Failed(val message: UiText) : LibraryUiState
}

/**
 * The library as screen states: Ready for each read, Failed when reading throws. [reloading] (a retry)
 * shows Loading first. Cancellation is passed on, never shown as a failure.
 */
internal fun Flow<Library>.asUiStates(reloading: Boolean): Flow<LibraryUiState> =
    map<Library, LibraryUiState> { LibraryUiState.Ready(it) }
        .onStart { if (reloading) emit(LibraryUiState.Loading) }
        .catch { e ->
            if (e is CancellationException) throw e
            emit(LibraryUiState.Failed(e.userText(UiText.Res(R.string.library_load_failed_body))))
        }

/**
 * A Library action that failed (approve, remove, save, forget…): shown as a banner. [retry] runs the
 * same action again.
 */
/**
 * [settings]: the Settings page the error names, read from its English message ("… a GitHub token in Settings →
 * Integrations → GitHub"), so the button still opens it when [message] is in another language.
 */
data class LibraryError(val title: UiText, val message: UiText, val retry: (() -> Unit)? = null, val settings: SettingsDestination? = null)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LibraryViewModel @Inject constructor(private val repository: LibraryRepository) : ViewModel() {

    /** Bumped by [retryLoad] to read the library again after a failure. */
    private val attempt = MutableStateFlow(0)

    val uiState: StateFlow<LibraryUiState> = attempt
        .flatMapLatest { n -> repository.library.asUiStates(reloading = n > 0) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryUiState.Loading)

    /** The search in Memory. */
    internal val memorySearch = MemorySearch(repository::searchMemory, uiState.mapNotNull { (it as? LibraryUiState.Ready)?.library }, viewModelScope)

    init {
        repository.refresh()
    }

    /** Reads the library again, after [LibraryUiState.Failed]. */
    fun retryLoad() {
        attempt.value++
        repository.refresh()
    }

    private val _error = MutableStateFlow<LibraryError?>(null)

    /** The last action that failed, until it's dismissed or retried. */
    val error: StateFlow<LibraryError?> = _error.asStateFlow()

    private val _opening = MutableStateFlow<String?>(null)

    /**
     * Where Memory should open once (a chat's "Noted" row, docs/design/learning.md): [dev.locus.core.model.MemoryLink.PROFILE]
     * for About you, or a note's key; null once the tab has opened it.
     */
    val opening: StateFlow<String?> = _opening.asStateFlow()

    fun openMemory(key: String?) { _opening.value = key }

    fun dismissError() { _error.value = null }

    /** Saves a memory topic: in general memory, or with [projectId] in that project's memory. */
    fun saveMemory(topic: String, summary: String, content: String, projectId: String? = null) =
        act(UiText.Res(R.string.library_error_save_memory, label(topic))) { repository.saveMemory(topic, summary, content, projectId) }
    /** Forgets a memory topic from general memory, or with [projectId] from that project's memory. */
    fun forgetMemory(topic: String, projectId: String? = null) =
        act(UiText.Res(R.string.library_error_forget_memory, label(topic))) { repository.forgetMemory(topic, projectId) }
    /** Moves a project's memory topic to general memory, where every chat can use it. */
    fun moveMemoryToGeneral(projectId: String, topic: String) =
        act(UiText.Res(R.string.library_error_move_memory, label(topic))) { repository.moveMemoryToGeneral(projectId, topic) }
    fun approveSkill(name: String) = act(UiText.Res(R.string.library_error_approve, name)) { repository.approveSkill(name) }
    fun rejectSkill(name: String) = act(UiText.Res(R.string.library_error_reject, name)) { repository.rejectSkill(name) }
    fun removeSkill(name: String) = act(UiText.Res(R.string.library_error_remove, name)) { repository.removeSkill(name) }
    /** Approves the draft as it was [shown]. */
    fun approveConnector(shown: Connector) = act(UiText.Res(R.string.library_error_approve_connector)) { repository.approveConnector(shown.id, shown) }

    /** MCP tools waiting for approval, by connector id (docs/design/mcp-connectors.md, "Tool pinning"). */
    val pendingTools: StateFlow<Map<String, List<dev.locus.core.data.mcp.PendingTool>>> get() = repository.pendingTools

    /** The skills MCP servers provide, on each connector's page. */
    internal val serverSkills = ServerSkillsModel(repository.serverSkills, viewModelScope) { act(UiText.Res(R.string.library_serverskills_save_failed), it) }

    /** MCP servers whose last tool listing stopped before the end, and why: said on the server's row. */
    val partToolLists: StateFlow<Map<String, dev.locus.core.data.mcp.McpListing.Partial>> get() = repository.partToolLists

    /**
     * Approves connector [id]'s waiting tools as they were [shown]: new chats can use them. When the server has listed
     * others since, nothing is approved and the answer is what waits now, to be shown first.
     */
    fun approveTools(id: String, shown: List<PendingTool>): List<PendingTool>? {
        fun newer() = pendingTools.value[id].orEmpty().takeIf { it.toSet() != shown.toSet() }
        newer()?.let { return it }
        // Asked again for each try: Try again after an error comes later.
        act(UiText.Res(R.string.library_error_approve_tools)) { if (newer() == null) repository.approveTools(id, shown) }
        return null
    }

    private var toolsChecked = false

    /**
     * Lists the tools of MCP connectors [ids] once per visit to Connectors, so a change made on a server
     * shows up for review even before a chat uses it. Failures stay on the server's health, not here.
     */
    fun checkMcpTools(ids: List<String>) {
        if (toolsChecked || ids.isEmpty()) return
        toolsChecked = true
        viewModelScope.launch { ids.forEach { id -> runCatching { repository.checkTools(id) } } }
    }

    /** Lists connector [id]'s tools once more, then [onDone]: the list itself says whether it's whole now. */
    fun checkToolsAgain(id: String, onDone: () -> Unit) {
        viewModelScope.launch {
            runCatching { repository.checkTools(id) }
            onDone()
        }
    }

    fun approveAgent(name: String) = act(UiText.Res(R.string.library_error_approve, name)) { repository.approveAgent(name) }
    fun rejectAgent(name: String) = act(UiText.Res(R.string.library_error_reject, name)) { repository.rejectAgent(name) }
    fun removeAgent(name: String) = act(UiText.Res(R.string.library_error_remove, name)) { repository.removeAgent(name) }
    fun rejectConnector(id: String) = act(UiText.Res(R.string.library_error_reject_connector)) { repository.rejectConnector(id) }
    fun removeConnector(id: String) = act(UiText.Res(R.string.library_error_remove_connector)) { repository.removeConnector(id) }
    /** Saves [value] as the key [name] of the connector or draft that was [shown]. */
    fun setSecret(shown: Connector, name: String, value: String) =
        act(UiText.Res(R.string.library_error_save_key)) { repository.setConnectorSecret(name, value, shown.id, shown.baseUrl) }
    /** The user confirmed where an older saved key goes (it was saved before Locus recorded that). */
    fun confirmKey(shown: Connector) = act(UiText.Res(R.string.library_error_confirm_key)) { repository.confirmConnectorKey(shown.id, shown.baseUrl) }
    /** [sentAs]: how [token] goes to the server, a bearer token or a named header or address parameter. */
    fun addMcpServer(name: String, url: String, token: String?, sentAs: Connector.Auth = Connector.Auth("bearer")) =
        signingIn(name, inForm = true) { repository.addMcpServer(name, url, token, consent, sentAs) }

    /** Adds a server from the catalogue, signing in when it needs to. [useSavedKey]: copy the built-in integration's saved key (inside the vault; it never comes here). */
    fun addMcpTemplate(template: McpTemplate, url: String, key: String?, env: List<Pair<String, String>>, useSavedKey: Boolean = false) {
        if (template.local == null && template.signIn && key.isNullOrBlank() && !useSavedKey) {
            signingIn(template.name, inForm = true) { repository.addMcpTemplate(template, url, key, env, consent = consent) }
        } else {
            adding(UiText.Res(R.string.library_error_add_server_body)) { repository.addMcpTemplate(template, url, key, env, useSavedKey) }
        }
    }

    /** Signs in to connector [id]; [name] is what the banner calls it. */
    fun signIn(id: String, name: String) = signingIn(name) { repository.signIn(id, consent) }

    /** Saves a local (Linux) MCP server; [env] pairs are variable name and secret value. Nothing starts yet. */
    fun addLocalMcpServer(name: String, command: String, args: List<String>, env: List<Pair<String, String>>) =
        adding(UiText.Res(R.string.library_error_add_server_body)) { repository.addLocalMcpServer(name, command, args, env) }

    /** Starts begun here, so Stop can cancel one that is still starting (the process is stopped too). */
    private val starts = mutableMapOf<String, kotlinx.coroutines.Job>()

    fun startLocalMcp(id: String) {
        starts[id]?.cancel()
        val job = act(UiText.Res(R.string.library_error_start_server)) { repository.startLocalMcp(id) }
        starts[id] = job
        job.invokeOnCompletion { if (starts[id] === job) starts.remove(id) }
    }

    /** Cancels a start begun here; one a chat began finishes starting first, then stops. */
    fun stopLocalMcp(id: String) {
        starts.remove(id)?.cancel()
        act(UiText.Res(R.string.library_error_stop_server)) { repository.stopLocalMcp(id) }
    }
    fun dismissSignIn() { _signIn.value = null }

    // ---- Services from templates (docs/design/integrations.md) --------------------------------------

    private val _setup = MutableStateFlow(ServiceSetup())

    /** Test connection and Add in a service's setup sheet. */
    val serviceSetup: StateFlow<ServiceSetup> = _setup.asStateFlow()

    private var setupJob: Job? = null

    /** The sheet opened or its fields changed: an earlier test result no longer says anything. */
    fun resetServiceSetup() {
        setupJob?.cancel()
        _setup.value = ServiceSetup()
    }

    fun testService(template: ConnectorTemplate, address: String, username: String, key: String) =
        testing { repository.testService(template, address, username, key) }

    fun testHomeAssistant(address: String, token: String) = testing { repository.testHomeAssistant(address, token) }

    fun addService(template: ConnectorTemplate, address: String, username: String, key: String) =
        adding { repository.addService(template, address, username, key) }

    fun addHomeAssistant(address: String, full: Boolean, token: String, rules: Connector.HomeAssistantRules) =
        adding { repository.addHomeAssistant(address, full, token, rules) }

    fun setHomeAssistantRules(id: String, rules: Connector.HomeAssistantRules) =
        act(UiText.Res(R.string.library_error_save_rules)) { repository.setHomeAssistantRules(id, rules) }

    private fun testing(block: suspend () -> ConnectionCheck) {
        setupJob?.cancel()
        setupJob = viewModelScope.launch {
            _setup.value = ServiceSetup(testing = true)
            val result = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A reason core words for the user, else the exception's own; an empty one is shown as our "The test failed."
                ConnectionCheck.Failed((e as? EngineTextError)?.text ?: EngineText.Plain(e.message.orEmpty()))
            }
            _setup.value = ServiceSetup(result = result)
        }
    }

    private fun adding(unexplained: UiText = UiText.Res(R.string.library_service_add_failed_body), block: suspend () -> Unit) {
        setupJob?.cancel()
        setupJob = viewModelScope.launch {
            _setup.value = _setup.value.copy(adding = true, error = null)
            try {
                block()
                _setup.value = ServiceSetup(added = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = e.userText(unexplained)
                _setup.value = _setup.value.copy(adding = false, error = error)
            }
        }
    }

    private val _signIn = MutableStateFlow<SignInStatus?>(null)

    /** Progress or the outcome of an MCP sign-in, shown as a banner on the Connectors tab. */
    val signInStatus: StateFlow<SignInStatus?> = _signIn

    /** The other site a sign-in is about to open, for the user to confirm first. */
    val consent = McpSignInConsent()

    private var signInJob: kotlinx.coroutines.Job? = null

    /** Stops waiting for the browser; the listener closes and nothing is saved. */
    fun cancelSignIn() {
        signInJob?.cancel()
        _signIn.value = null
        if (_setup.value.adding) resetServiceSetup()
    }

    /** [inForm]: an add sheet waits for this one, and is told how it ended ([serviceSetup]); once it's closed the page is. */
    private fun signingIn(label: String, inForm: Boolean = false, block: suspend () -> Unit) {
        signInJob?.cancel()
        signInJob = viewModelScope.launch {
            _signIn.value = SignInStatus.Working(label)
            if (inForm) _setup.value = ServiceSetup(adding = true)
            val result = runCatching { block() }
            // Cancelled, or another sign-in took its place: the banner is no longer this one's, whatever it ended with.
            if (!isActive || result.exceptionOrNull() is CancellationException) return@launch
            val problem = result.exceptionOrNull()?.userText(UiText.Res(R.string.library_connectors_sign_in_failed))
            val formOpen = inForm && _setup.value.adding
            // The page first: once the form says how it ended, nothing says it's still going on.
            _signIn.value = problem?.takeUnless { formOpen }?.let { SignInStatus.Failed(it, retry = { signingIn(label, block = block) }) }
            if (formOpen) _setup.value = ServiceSetup(error = problem, added = problem == null)
        }
    }

    // ---- Skill import ---------------------------------------------------------------------------

    private val _import = MutableStateFlow<SkillImportStatus?>(null)

    /** Progress or the outcome of an import, shown as a banner on the Skills tab. */
    val importStatus: StateFlow<SkillImportStatus?> = _import

    private var importJob: kotlinx.coroutines.Job? = null

    fun importSkillFromGitHub(url: String) = importing(UiText.Res(R.string.library_skills_importing_github)) { repository.fetchSkill(url) }

    fun importSkillZip(uri: Uri) = importing(UiText.Res(R.string.library_skills_importing_zip)) { repository.readSkillZip(uri) }

    /**
     * Saves the reviewed import under its own name: a new draft, or, when the name is taken, a new
     * version of that skill once approved. When its manifest grows, [acceptedNewPermissions] must be
     * true: the sheet asks for that before it enables Replace.
     */
    fun saveImport(acceptedNewPermissions: Boolean = false) {
        val review = _import.value as? SkillImportStatus.Review ?: return
        if (review.review.diff?.grown == true && !acceptedNewPermissions) return
        save(review.bundle, review.bundle.name)
    }

    /**
     * Saves the reviewed import under [name]; check it with [SkillImportStatus.Review.renameProblem] first. The name is
     * looked up again here: when a chat has drafted a skill under it since, nothing is saved and the review says it's taken.
     */
    fun renameImport(name: String) {
        val review = _import.value as? SkillImportStatus.Review ?: return
        val chosen = name.trim()
        if (importJob?.isActive == true || review.renameProblem(chosen) != null) return
        importJob = viewModelScope.launch {
            if (repository.skillClash(chosen) == SkillClash.None) saveNow(review.bundle, chosen) else _import.value = review.copy(taken = review.taken + chosen)
        }
    }

    fun cancelImport() {
        importJob?.cancel()
        _import.value = null
    }

    private fun importing(label: UiText, fetch: suspend () -> SkillBundle) {
        importJob?.cancel()
        importJob = viewModelScope.launch {
            _import.value = SkillImportStatus.Working(label)
            _import.value = try {
                val bundle = fetch()
                // Nothing is saved before the user has read what it declares (and what it changes).
                SkillImportStatus.Review(bundle, repository.reviewImport(bundle), repository.skillClash(bundle.name), repository.skillNames())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SkillImportStatus.Failed(e.userText(UiText.Res(R.string.library_skills_import_failed_body)))
            }
        }
    }

    private fun save(bundle: SkillBundle, name: String) {
        importJob = viewModelScope.launch { saveNow(bundle, name) }
    }

    private suspend fun saveNow(bundle: SkillBundle, name: String) {
        _import.value = try {
            repository.saveImportedSkill(bundle, name)
            SkillImportStatus.Imported(name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SkillImportStatus.Failed(e.userText(UiText.Res(R.string.library_skills_save_failed_body)))
        }
    }

    private val _file = MutableStateFlow<SkillFileView?>(null)

    /** A skill file opened for review. */
    val openFile: StateFlow<SkillFileView?> = _file

    fun openSkillFile(skill: AgentHome.Skill, path: String) = act(UiText.Res(R.string.library_skills_open_file_failed, path)) {
        val bytes = repository.skillFile(skill.name, path, skill.draft) ?: throw Failure(UiText.Res(R.string.library_skills_file_gone))
        _file.value = SkillFileView(skill.name, path, bytes.size, textOf(bytes))
    }

    fun closeSkillFile() { _file.value = null }

    /**
     * Runs a Library action. A failure is shown as [error] titled [title], with a retry, instead of
     * crashing the app; cancellation (leaving the screen, Stop) is passed on, never reported.
     */
    private fun act(title: UiText, block: suspend () -> Unit): Job = viewModelScope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // What did change before the failure shows; nothing is left half-drawn.
            repository.refresh()
            _error.value = LibraryError(
                title = title,
                message = (e as? Failure)?.text ?: e.userText(UiText.Res(dev.locus.core.designsystem.R.string.common_error_generic)),
                retry = { _error.value = null; act(title, block) },
                settings = SettingsDestination.inText(e.message),
            )
        }
    }

    /** A failure in our own words (the rest are the data layer's). */
    private class Failure(val text: UiText) : Exception()

    /** A memory topic's name as Library shows it. */
    private fun label(topic: String) = topic.replace('-', ' ')

    internal companion object {
        private const val PREVIEW_BYTES = 64 * 1024

        /** UTF-8 text without NUL bytes is shown (the first 64 KB); anything else counts as binary. */
        fun textOf(bytes: ByteArray): String? {
            val head = bytes.copyOf(minOf(bytes.size, PREVIEW_BYTES))
            if (head.any { it == 0.toByte() }) return null
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            // A cut may split a multi-byte character; drop up to 3 trailing bytes before deciding.
            for (trim in 0..minOf(3, head.size)) {
                val text = runCatching { decoder.reset().decode(java.nio.ByteBuffer.wrap(head, 0, head.size - trim)).toString() }.getOrNull()
                if (text != null) return if (bytes.size > PREVIEW_BYTES) "$text\n…" else text
                if (bytes.size <= PREVIEW_BYTES) return null
            }
            return null
        }
    }
}
