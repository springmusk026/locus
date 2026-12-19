package dev.locus.feature.workspace

import android.text.format.Formatter
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.FileTypeIcon
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.cardSegment
import dev.locus.core.designsystem.relativeTime
import dev.locus.feature.workspace.linux.LinuxCard

/** A folder's entries; the workspace's top has Linux's card and the connected folders first. */
@Composable
internal fun FolderList(state: WorkspaceUiState, padding: PaddingValues, actions: FolderListActions) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, top = padding.calculateTopPadding() + Spacing.sm, bottom = Spacing.xxl),
    ) {
        // A connected folder says once, above its files, that Linux can't see it (docs/design/connected-folders.md).
        if (state.connectedFolder != null) {
            item(key = "connected-linux-note") {
                SectionNote(stringResource(R.string.workspace_files_connected_linux_note), Modifier.padding(bottom = Spacing.sm))
            }
        }
        // The workspace's root has Linux's card first (docs/design/linux-setup.md), then the files.
        if (state.folder == ".") workspaceTop(state, actions)
        entries(state.entries, actions.onOpen)
    }
}

private fun LazyListScope.workspaceTop(state: WorkspaceUiState, actions: FolderListActions) {
    item(key = "linux") { LinuxCard(actions.onOpenTerminal, Modifier.padding(bottom = Spacing.lg), onOpenHealth = actions.onOpenHealth) }
    connectedFolders(state.connected, onConnect = actions.onConnect, onOpen = actions.onOpenConnected, onManage = actions.onManage)
    item(key = "connected-gap") { Spacer(Modifier.height(Spacing.lg)) }
    item(key = "files-label") { SectionLabel(stringResource(R.string.workspace_files_label), Modifier.padding(bottom = Spacing.sm)) }
    if (state.entries.isEmpty()) {
        item(key = "files-empty") {
            EmptyState(
                title = stringResource(R.string.workspace_files_workspace_empty_title),
                body = stringResource(R.string.workspace_files_empty_body),
                icon = LocusIcons.Folder,
            )
        }
    }
}

private fun LazyListScope.entries(entries: List<WorkspaceEntry>, onOpen: (WorkspaceEntry) -> Unit) {
    val count = entries.size
    items(count, key = { entries[it].path }) { i ->
        val entry = entries[i]
        ListRow(
            title = entry.name,
            modifier = Modifier.cardSegment(i, count),
            onClick = { onOpen(entry) },
            leading = { FileTypeIcon(entry.name, entry.isDirectory) },
            meta = { EntryMeta(entry) },
            trailing = { if (entry.isDirectory) Icon(LocusIcons.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        )
    }
}

@Composable
private fun EntryMeta(entry: WorkspaceEntry) {
    val modified = relativeTime(entry.modified)
    SupportingText(
        if (entry.isDirectory) modified else stringResource(R.string.workspace_files_row_meta, Formatter.formatShortFileSize(LocalContext.current, entry.size), modified),
        style = LocusType.mono,
    )
}
