package dev.locus.feature.workspace

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.data.repository.WorkspaceRepository
import dev.locus.core.designsystem.UiText
import dev.locus.core.linux.EngineTextError
import dev.locus.feature.workspace.linux.toUiText
import dev.locus.feature.workspace.preview.FileLoader
import dev.locus.feature.workspace.preview.OpenFile
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class WorkspaceUiState(
    val folder: String = ".",
    val entries: List<WorkspaceEntry> = emptyList(),
    val openFile: OpenFile? = null,
    val showTrash: Boolean = false,
    /** Workspace → Linux, seen from the top. */
    val showLinux: Boolean = false,
    val trash: List<TrashEntry> = emptyList(),
    val message: UiText? = null,
    /** The trash entry the [message] can undo (a delete just made), offered as Undo on the snackbar. */
    val undoTrashId: String? = null,
    val loading: Boolean = true,
    /** A file opened from elsewhere (Home, a chat's sent file) that is still being read; the screen shows it loading. */
    val opening: String? = null,
    /** Workspace → Connected folders (docs/design/connected-folders.md), each with how it's doing (null while checking). */
    val connected: List<ConnectedFolderRow> = emptyList(),
    /** Projects a connected folder can be linked to. */
    val projects: List<dev.locus.core.model.Project> = emptyList(),
    /** A folder just picked, waiting for its name before it's connected. */
    val pendingConnect: PendingConnect? = null,
    /** The connected folder whose sheet is open. */
    val managing: String? = null,
    /** Why the open connected folder can't be listed (its grant was lost, it's gone); null when it can. */
    val folderError: UiText? = null,
    /**
     * A connected folder's file waiting for "Delete" to be confirmed: deleting it removes it from the
     * person's own storage (and anything syncing it), so it asks first, as the agent's delete_path does.
     */
    val confirmingDelete: PendingDelete? = null,
) {
    /** The connected folder [folder] is in, or null for a workspace folder. */
    val connectedFolder: dev.locus.core.model.ConnectedFolder?
        get() = folder.split('/').takeIf { it.size >= 2 && it[0] == dev.locus.core.model.ConnectedFolders.PREFIX }
            ?.let { parts -> connected.firstOrNull { it.folder.name == parts[1] }?.folder }
}

/** A password given for the open PDF [file] ([WorkspaceViewModel.pdfPassword]); never printed. */
class PdfPassword(val file: OpenFile, val value: String) {
    override fun toString() = "PdfPassword(${file.path})"
}

/** A file in a connected folder about to be deleted: its [path], its [name] and where the [folder] is on the phone. */
data class PendingDelete(val path: String, val name: String, val folder: String)

/** A connected folder and how it's doing; [status] is null until checked. */
data class ConnectedFolderRow(val folder: dev.locus.core.model.ConnectedFolder, val status: dev.locus.core.data.folders.FolderStatus? = null)

/** What the picker returned and the name being typed; [reconnectId] when it replaces a folder's lost grant. */
data class PendingConnect(val picked: dev.locus.core.data.folders.PickedFolder, val suggestedName: String)

@HiltViewModel
class WorkspaceViewModel @Inject constructor(
    private val repository: WorkspaceRepository,
    private val workspace: Workspace,
    /**
     * Where files are read. Injected rather than Dispatchers.IO so a test's reads run on its scheduler:
     * with the real IO pool, the load resumed on a worker thread under the test's unconfined Main and
     * raced the test thread (the "opening" state was already cleared before it was checked).
     */
    @param:IoDispatcher private val io: CoroutineDispatcher,
    /** At critical heat, running Linux services to suggest stopping; null in tests that don't need it. */
    private val linuxHeat: dev.locus.core.data.device.LinuxHeatAdvice? = null,
    /** Connected folders (docs/design/connected-folders.md); null in tests that don't need them. */
    private val folders: dev.locus.core.data.folders.ConnectedFolderRepository? = null,
    /** The projects a connected folder can be linked to; null in tests that don't need them. */
    private val projects: dev.locus.core.data.repository.ProjectRepository? = null,
) : ViewModel() {

    /** Services to suggest stopping while the phone is critically hot (never stopped without the user). */
    val heatServices: StateFlow<List<String>> = linuxHeat?.suggestion ?: MutableStateFlow(emptyList())

    fun stopServicesForHeat() = linuxHeat?.stopAll()

    fun dismissHeatServices() = linuxHeat?.dismiss()

    private val _uiState = MutableStateFlow(WorkspaceUiState())
    val uiState: StateFlow<WorkspaceUiState> = _uiState.asStateFlow()

    /**
     * The listings of folders seen this session, for [upState] and for [up] to show before they're read
     * again. Before `init`, whose first refresh records the root's.
     */
    private val listings = FolderListings()

    /**
     * The password given for the PDF on screen, with the very file it was given for: kept while that file stays open,
     * so leaving the screen and coming back (another screen on top) doesn't ask again, as a rotation never did. In
     * memory only, never in saved state (#595): a process death asks again. A file opened anew, even the same one,
     * starts without it.
     */
    private val _pdfPassword = MutableStateFlow<PdfPassword?>(null)
    val pdfPassword: StateFlow<PdfPassword?> = _pdfPassword.asStateFlow()

    init {
        refresh()
        folders?.let { repo ->
            viewModelScope.launch {
                repo.folders.collect { list ->
                    _uiState.update { s -> s.copy(connected = list.map { f -> ConnectedFolderRow(f, s.connected.firstOrNull { it.folder == f }?.status) }) }
                    checkFolders()
                }
            }
        }
        projects?.let { repo -> viewModelScope.launch { repo.all.collect { list -> _uiState.update { it.copy(projects = list) } } } }
        // A closed or replaced file's password goes with it ([pdfPasswordFor] already ignores it).
        viewModelScope.launch { _uiState.collect { s -> _pdfPassword.update { p -> p?.takeIf { it.file === s.openFile } } } }
    }

    /** The password given for [file] while it's still the open file; null otherwise. */
    fun pdfPasswordFor(file: OpenFile, given: PdfPassword? = _pdfPassword.value): String? =
        given?.takeIf { it.file === file && _uiState.value.openFile === file }?.value

    /** The user gave [password] for [file], the open PDF. */
    fun givePdfPassword(file: OpenFile, password: String) {
        if (_uiState.value.openFile === file) _pdfPassword.value = PdfPassword(file, password)
    }

    /** Asks each connected folder's provider how it's doing (one query each). */
    private fun checkFolders() {
        val repo = folders ?: return
        viewModelScope.launch {
            val rows = _uiState.value.connected.map { row -> row.copy(status = runCatching { repo.status(row.folder) }.getOrNull()) }
            _uiState.update { s -> s.copy(connected = s.connected.map { r -> rows.firstOrNull { it.folder.id == r.folder.id } ?: r }) }
        }
    }

    /** The listing in flight. A newer refresh replaces it, so an older read can't land last and undo a newer one. */
    private var refreshing: Job? = null

    /**
     * Lists the folder and the trash. Each call cancels the one before it: two refreshes in a row (a delete
     * and then another) read on the IO pool and could finish in either order, and the older one's list
     * (one file still there, one fewer in Trash) would then overwrite the newer.
     */
    fun refresh(): Job {
        refreshing?.cancel()
        return launchSafely { list() }.also { refreshing = it }
    }

    private suspend fun list() {
        val folder = _uiState.value.folder
        val inConnected = repository.isConnected(folder)
        val entries = try {
            repository.list(folder).inListOrder()
        } catch (e: Exception) {
            if (e is CancellationException || !inConnected) throw e
            // A connected folder that can't be listed shows why in place of its files.
            _uiState.update { it.copy(entries = emptyList(), folderError = (e as? EngineTextError)?.text?.toUiText() ?: forUser(e.message), loading = false) }
            checkFolders()
            return
        }
        val trash = repository.trash()
        // Replaced while reading: the newer refresh writes.
        currentCoroutineContext().ensureActive()
        listings.record(folder, entries)
        _uiState.update { it.copy(entries = entries, trash = trash, loading = false, folderError = null) }
    }

    /** Opens connected folder [folder] in the browser. */
    fun openConnected(folder: dev.locus.core.model.ConnectedFolder) {
        openedFromOutside = false
        _uiState.update { it.copy(folder = dev.locus.core.model.ConnectedFolders.pathOf(folder), loading = true, folderError = null, entries = emptyList()) }
        refresh()
    }

    /** The folder picker returned [uri]: name it before connecting, or, for [reconnectId], point that folder at it. */
    fun picked(uri: String, reconnectId: String? = null) = launchSafely {
        val repo = folders ?: return@launchSafely
        if (reconnectId != null) {
            repo.reconnect(reconnectId, uri)
            // It may now point at another folder: what was listed under it is no longer what's there.
            forgetListingsOf(reconnectId)
            _uiState.update { it.copy(message = UiText.Res(R.string.workspace_files_reconnected)) }
            checkFolders()
            refresh()
            return@launchSafely
        }
        val picked = repo.describe(uri)
        val taken = _uiState.value.connected.map { it.folder.name }
        _uiState.update { it.copy(pendingConnect = PendingConnect(picked, dev.locus.core.model.ConnectedFolders.suggest(picked.displayName, taken))) }
    }

    fun cancelConnect() = _uiState.update { it.copy(pendingConnect = null) }

    /** Connects the picked folder as [name]. */
    fun connect(name: String, readOnly: Boolean) = launchSafely {
        val pending = _uiState.value.pendingConnect ?: return@launchSafely
        val folder = folders?.connect(pending.picked.uri, name.trim(), readOnly, pending.picked.source) ?: return@launchSafely
        _uiState.update { it.copy(pendingConnect = null, message = UiText.Res(R.string.workspace_files_connected_message, folder.name)) }
    }

    fun manage(id: String?) = _uiState.update { it.copy(managing = id) }

    /** Saves a connected folder's switches and project links. */
    fun saveFolder(folder: dev.locus.core.model.ConnectedFolder) = launchSafely { folders?.save(folder) }

    /** Drops the listings of connected folder [id] and everything in it ([FolderListings.dropUnder]). */
    private fun forgetListingsOf(id: String) {
        _uiState.value.connected.firstOrNull { it.folder.id == id }?.let { listings.dropUnder(dev.locus.core.model.ConnectedFolders.pathOf(it.folder)) }
    }

    /** Disconnects [id]: Locus loses access; the files stay. */
    fun disconnect(id: String) = launchSafely {
        val name = _uiState.value.connected.firstOrNull { it.folder.id == id }?.folder?.name
        // Before removing it: once it's gone from [WorkspaceUiState.connected], connectedFolder no longer finds it.
        val leaving = _uiState.value.connectedFolder?.id == id
        forgetListingsOf(id)
        folders?.remove(id)
        val disconnected = UiText.Res(R.string.workspace_files_disconnected_message, name.orEmpty())
        _uiState.update { it.copy(managing = null, message = disconnected) }
        if (!leaving) return@launchSafely
        // Back to the workspace's top: its listing from earlier at once (loading if none), never the folder's files.
        val top = listings["."]
        _uiState.update { it.copy(folder = ".", entries = top.orEmpty(), loading = top == null, folderError = null, openFile = null, showTrash = false) }
        refresh()
    }

    fun open(entry: WorkspaceEntry) {
        // A file picked from the list closes back to the list, whatever opened the screen.
        openedFromOutside = false
        if (entry.isDirectory) {
            // Its listing from earlier this session, or loading: never the folder it was opened from.
            val cached = listings[entry.path]
            _uiState.update { it.copy(folder = entry.path, entries = cached.orEmpty(), loading = cached == null, folderError = null) }
            refresh()
        } else if (repository.isConnected(entry.path)) {
            // A connected folder's file: the viewers read a copy; Open with… and Share use the provider's address.
            launchSafely {
                val (copy, uri) = repository.viewConnected(entry.path)
                _uiState.update { it.copy(openFile = FileLoader.load(entry.path, copy, io).copy(modified = entry.modified, contentUri = uri)) }
            }
        } else {
            launchSafely { _uiState.update { it.copy(openFile = FileLoader.load(entry.path, workspace.resolve(entry.path), io)) } }
        }
    }

    /** Set while a file opened from outside (Home's Recent files) is shown: closing it leaves the screen. */
    private var openedFromOutside = false

    /** Whether [openFromOutside] has run: it acts once per screen, not again after a rotation. */
    private var outsideHandled = false

    /**
     * Opens [path] (relative to the workspace) in the file viewer, as a tap on its row would, for a screen
     * opened on a file from elsewhere (Home's Recent files). Back then returns where it came from rather than
     * to the folder list. A file that has since been moved or deleted leaves the list showing, with a message.
     */
    fun openFromOutside(path: String) {
        if (outsideHandled) return
        outsideHandled = true
        _uiState.update { it.copy(opening = path) }
        launchSafely {
            try {
                val file = runCatching { workspace.resolve(path) }.getOrNull()
                if (file == null || !file.isFile) {
                    _uiState.update { it.copy(message = UiText.Res(R.string.workspace_files_gone, path.substringAfterLast('/'))) }
                    return@launchSafely
                }
                val loaded = FileLoader.load(path, file, io)
                openedFromOutside = true
                _uiState.update { it.copy(openFile = loaded) }
            } finally {
                _uiState.update { it.copy(opening = null) }
            }
        }
    }

    /**
     * Whether [up] stays in the Workspace. When it doesn't, the screen leaves its back to the app, so the
     * back gesture peeks at the screen underneath (predictive back) instead of being caught here.
     */
    fun canGoUp(state: WorkspaceUiState = _uiState.value): Boolean = when {
        state.openFile != null -> !openedFromOutside
        else -> state.showTrash || state.showLinux || state.folder != "."
    }

    /** Returns false when already at the root (or closing a file opened from outside), so the screen can pop instead. */
    fun up(): Boolean {
        val state = _uiState.value
        when {
            state.openFile != null && openedFromOutside -> {
                openedFromOutside = false
                return false
            }
            state.openFile != null || state.showTrash || state.showLinux -> _uiState.update { pageUnder(it, listings) ?: it }
            state.folder != "." -> {
                // The parent's listing from earlier at once (what back peeked at), refreshed.
                _uiState.update { pageUnder(it, listings) ?: it }
                refresh()
            }
            else -> return false
        }
        return true
    }

    /**
     * What [up] would show from [state], for back to peek at (docs/design/design-system.md, "Page motion"):
     * the folder under a file or the trash, or the parent folder with its listing from earlier this session
     * (loading when it hasn't been listed). Null when back leaves the screen ([canGoUp]).
     */
    fun upState(state: WorkspaceUiState = _uiState.value): WorkspaceUiState? = if (canGoUp(state)) pageUnder(state, listings) else null

    fun showTrash(show: Boolean) = _uiState.update { it.copy(showTrash = show) }

    fun showLinux() = _uiState.update { it.copy(showLinux = true) }

    fun import(uris: List<Uri>) = launchSafely {
        uris.forEach { repository.import(it, _uiState.value.folder) }
        _uiState.update { it.copy(message = UiText.Plural(R.plurals.workspace_files_imported, uris.size)) }
        refresh()
    }

    fun export(path: String, uri: Uri) = launchSafely {
        repository.export(path, uri)
        _uiState.update { it.copy(message = UiText.Res(R.string.workspace_files_exported, path.substringAfterLast('/'))) }
    }

    /**
     * Delete from the viewer. A workspace file goes to Trash at once (the message offers Undo); a file in
     * a connected folder is deleted from the person's storage, so it waits for [confirmDelete].
     */
    fun requestDelete(path: String) {
        if (!repository.isConnected(path)) {
            delete(path)
            return
        }
        val folder = _uiState.value.connected.firstOrNull { path.startsWith("${dev.locus.core.model.ConnectedFolders.PREFIX}/${it.folder.name}/") }?.folder
        _uiState.update { it.copy(confirmingDelete = PendingDelete(path, path.substringAfterLast('/'), folder?.let { it.source.ifBlank { it.name } } ?: path.substringBeforeLast('/'))) }
    }

    /** Deletes the connected file [requestDelete] asked about. */
    fun confirmDelete() {
        val pending = _uiState.value.confirmingDelete ?: return
        _uiState.update { it.copy(confirmingDelete = null) }
        delete(pending.path)
    }

    fun cancelDelete() = _uiState.update { it.copy(confirmingDelete = null) }

    fun delete(path: String) = launchSafely {
        openedFromOutside = false
        val entry = repository.delete(path)
        val what = UiText.Res(if (entry.folderId != null) R.string.workspace_files_deleted_connected else R.string.workspace_files_moved_to_trash)
        _uiState.update { it.copy(openFile = null, message = what, undoTrashId = entry.id) }
        refresh()
    }

    fun restore(id: String) = launchSafely {
        val path = repository.restore(id)
        // The file is back in its folder, which may have been made again on the way: earlier listings are stale.
        listings.clear()
        _uiState.update { it.copy(message = UiText.Res(R.string.workspace_files_restored, path), undoTrashId = null) }
        refresh()
    }

    fun purge(id: String) = launchSafely {
        repository.purge(id)
        refresh()
    }

    /** Deletes everything in the trash for good, after the screen asked. */
    fun emptyTrash() = launchSafely {
        val entries = repository.trash()
        entries.forEach { repository.purge(it.id) }
        _uiState.update { it.copy(message = UiText.Plural(R.plurals.workspace_trash_emptied, entries.size)) }
        refresh()
    }

    fun messageShown() = _uiState.update { it.copy(message = null, undoTrashId = null) }

    private fun launchSafely(block: suspend () -> Unit) = viewModelScope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            // A refresh replaced by a newer one (or the screen closing): nothing went wrong.
            throw e
        } catch (e: Throwable) {
            // Anything else (a file too big to read included) shows as a message, as before.
            _uiState.update { it.copy(message = (e as? EngineTextError)?.text?.toUiText() ?: e.message?.let(UiText::Plain) ?: UiText.Res(dev.locus.core.designsystem.R.string.common_error_generic), loading = false) }
        }
    }
}

/**
 * The file layer's message (written for the agent, in English: it's core's) as the person reads it, beside a
 * Reconnect button: its advice for the agent becomes advice for the person, in the same language.
 */
internal fun forUser(message: String?): UiText =
    message?.let { UiText.Plain(it.replace("Ask the user to reconnect it in Workspace → Connected folders.", "Tap Reconnect and pick the folder again.")) }
        ?: UiText.Res(R.string.workspace_files_folder_unreadable)
