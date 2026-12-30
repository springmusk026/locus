package dev.locus.feature.workspace

import android.text.format.Formatter
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.FileTypeIcon
import dev.locus.core.designsystem.JoinedBar
import dev.locus.core.designsystem.JoinedDoor
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.joinedItems
import dev.locus.core.designsystem.relativeTime
import dev.locus.feature.workspace.linux.LinuxRow
import dev.locus.feature.workspace.linux.LinuxViewModel
import dev.locus.feature.workspace.linux.isInstalled

/** A folder's entries. The workspace's top has the tools and Linux's state above them, and the connected folders below. */
@Composable
internal fun FolderList(state: WorkspaceUiState, padding: PaddingValues, actions: FolderListActions) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        // A connected folder says once, above its files, that Linux can't see it (docs/design/connected-folders.md).
        if (state.connectedFolder != null) {
            item(key = "connected-linux-note") {
                SectionNote(stringResource(R.string.workspace_files_connected_linux_note), Modifier.padding(bottom = Spacing.sm))
            }
        }
        val top = state.folder == "."
        if (top) beforeFiles(state.entries.isEmpty(), actions)
        joinedItems(state.entries, key = { it.path }) { EntryRow(it, actions.onOpen) }
        if (top) connectedFolders(state.connected, onConnect = actions.onConnect, onOpen = actions.onOpenConnected, onManage = actions.onManage)
    }
}

private fun LazyListScope.beforeFiles(empty: Boolean, actions: FolderListActions) {
    item(key = "tools") { Tools(actions) }
    item(key = "linux") { LinuxRow(actions.onOpenLinux, Modifier.padding(top = Spacing.md)) }
    item(key = "files-label") {
        SectionLabel(stringResource(R.string.workspace_files_label), action = stringResource(R.string.workspace_files_import_action), large = true, onAction = actions.onImport)
    }
    if (empty) item(key = "files-empty") {
        EmptyState(
            title = stringResource(R.string.workspace_files_workspace_empty_title),
            body = stringResource(R.string.workspace_files_empty_body),
            icon = LocusIcons.Folder,
        )
    }
}

/** The places Workspace leads to. The terminal joins them once there's a Linux to open it in; until then Linux's row is its place. */
@Composable
private fun Tools(actions: FolderListActions, viewModel: LinuxViewModel = hiltViewModel()) {
    val linux by viewModel.uiState.collectAsStateWithLifecycle()
    val terminal = stringResource(R.string.workspace_files_terminal)
    val browser = stringResource(R.string.workspace_files_browser)
    val trash = stringResource(R.string.workspace_files_trash_title)
    JoinedBar(
        listOfNotNull(
            JoinedDoor(terminal, LocusIcons.Terminal, terminal, onClick = actions.onOpenTerminal).takeIf { linux.panel.isInstalled },
            JoinedDoor(browser, LocusIcons.Globe, browser, onClick = actions.onOpenBrowser),
            JoinedDoor(trash, LocusIcons.Trash, trash, onClick = actions.onOpenTrash),
        ),
    )
}

@Composable
private fun EntryRow(entry: WorkspaceEntry, onOpen: (WorkspaceEntry) -> Unit) = ListRow(
    title = entry.name,
    titleMaxLines = 2,
    onClick = { onOpen(entry) },
    leading = { FileTypeIcon(entry.name, entry.isDirectory) },
    meta = { EntryMeta(entry) },
    trailing = if (entry.isDirectory) ({ RowChevron() }) else null,
    strong = true,
)

@Composable
private fun EntryMeta(entry: WorkspaceEntry) {
    val modified = relativeTime(entry.modified)
    SupportingText(
        if (entry.isDirectory) modified else stringResource(R.string.workspace_files_row_meta, Formatter.formatShortFileSize(LocalContext.current, entry.size), modified),
        style = LocusType.rowSupporting,
    )
}
