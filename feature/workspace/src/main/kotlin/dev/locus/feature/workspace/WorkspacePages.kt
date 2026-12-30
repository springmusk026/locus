package dev.locus.feature.workspace

import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.model.ConnectedFolders

/**
 * Which page of the Workspace is showing, for its page motion and predictive back
 * (docs/design/design-system.md, "Page motion"): a [folder], the [trash] (seen from that folder), [linux] or an open
 * [file]. A file opened from elsewhere is its file's page while it loads, so loading it doesn't move.
 */
data class WorkspacePage(val folder: String, val trash: Boolean = false, val file: String? = null, val linux: Boolean = false) {
    /** How deep the page is: the folder's segments, one more for the trash, Linux or a file. Back goes shallower. */
    val depth: Int
        get() = (if (folder == ".") 0 else folder.count { it == '/' } + 1) + (if (trash || linux || file != null) 1 else 0)

    /** One of the app's own pages, with its name large; a folder and a file are the user's. */
    val own: Boolean get() = file == null && (trash || linux || folder == ".")

    /** Where the Linux row or page is on screen, and with it Linux's questions. */
    val showsLinux: Boolean get() = linux || this == WorkspacePage(".")

    companion object {
        fun of(state: WorkspaceUiState): WorkspacePage {
            val file = state.openFile?.path ?: state.opening
            return WorkspacePage(state.folder, trash = file == null && state.showTrash, file = file, linux = file == null && !state.showTrash && state.showLinux)
        }
    }
}

/** The folder up from [state]'s: its parent, and from a connected folder's top the workspace, where it's listed. */
internal fun parentOf(state: WorkspaceUiState): String =
    state.folder.substringBeforeLast('/', ".").let { if (it == ConnectedFolders.PREFIX && state.connectedFolder != null) "." else it }

/**
 * What going up from [state] shows (pure): the folder under an open file or the trash (its entries are
 * still in the state), else the parent folder with its listing in [listings], or loading when there's
 * none. Null at the workspace's top. Whether up stays in the screen at all is [WorkspaceViewModel.canGoUp]'s.
 */
internal fun pageUnder(state: WorkspaceUiState, listings: FolderListings): WorkspaceUiState? = when {
    state.openFile != null -> state.copy(openFile = null)
    state.showTrash -> state.copy(showTrash = false)
    state.showLinux -> state.copy(showLinux = false)
    state.folder != "." -> {
        val parent = parentOf(state)
        val cached = listings[parent]
        state.copy(folder = parent, entries = cached.orEmpty(), loading = cached == null, folderError = null)
    }
    else -> null
}

/**
 * The listings of the folders seen this session, the most recent [size] (enough for the trail back up a
 * deep folder), so back can show a parent before it's read again. The UI thread's, not thread-safe.
 */
internal class FolderListings(private val size: Int = DEFAULT_SIZE) {
    private val listings = LinkedHashMap<String, List<WorkspaceEntry>>()

    operator fun get(folder: String): List<WorkspaceEntry>? = listings[folder]

    fun record(folder: String, entries: List<WorkspaceEntry>) {
        listings.remove(folder)
        listings[folder] = entries
        while (listings.size > size) listings.remove(listings.keys.first())
    }

    /** Forgets [folder]'s listing and those of every folder in it (a connected folder disconnected or moved). */
    fun dropUnder(folder: String) {
        listings.keys.removeAll { it == folder || it.startsWith("$folder/") }
    }

    fun clear() = listings.clear()

    private companion object {
        const val DEFAULT_SIZE = 16
    }
}

/**
 * What a page shows: the [state], and for an open file the viewer's choices ([showSource], the marked
 * [line]), so a page animating out keeps showing what it showed. Kept as a page's snapshot, so a PDF's
 * password isn't in it: only the file on screen gets that.
 */
internal class WorkspaceView(
    val state: WorkspaceUiState,
    val showSource: Boolean = false,
    val line: Int? = null,
)

/**
 * How many pages' last views the Workspace keeps (PageSnapshots): the page on screen, the one under it and
 * one animating out. A view can hold a whole file's text, so no more.
 */
internal const val WORKSPACE_SNAPSHOTS = 3

/** What a folder's list does when tapped: open an entry, and at the top the tools, Linux and the connected folders. */
internal class FolderListActions(
    val onOpen: (WorkspaceEntry) -> Unit,
    val onImport: () -> Unit,
    val onOpenTerminal: () -> Unit,
    val onOpenBrowser: () -> Unit,
    val onOpenTrash: () -> Unit,
    val onOpenLinux: () -> Unit,
    val onConnect: () -> Unit,
    val onOpenConnected: (dev.locus.core.model.ConnectedFolder) -> Unit,
    val onManage: (String) -> Unit,
)
