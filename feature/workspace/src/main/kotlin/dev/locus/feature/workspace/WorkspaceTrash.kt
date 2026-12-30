package dev.locus.feature.workspace

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.FileTypeIcon
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.joinedItems
import dev.locus.core.designsystem.relativeTime

/** Deleted and overwritten files, each with Restore and Delete for good. They stay until the person deletes them. */
@Composable
internal fun TrashList(state: WorkspaceUiState, onRestore: (String) -> Unit, onPurge: (String) -> Unit, padding: PaddingValues) {
    // The trash entry waiting for "Delete permanently" to be confirmed.
    var purging by remember { mutableStateOf<String?>(null) }
    SheetFor(state.trash.firstOrNull { it.id == purging }) { entry ->
        ConfirmSheet(
            title = stringResource(R.string.workspace_trash_purge_title),
            message = stringResource(R.string.workspace_trash_purge_message, entry.originalPath),
            confirmLabel = stringResource(R.string.workspace_files_delete),
            tone = Tone.Critical,
            onConfirm = { onPurge(entry.id); purging = null },
            onDismiss = { purging = null },
        )
    }
    if (state.trash.isEmpty()) {
        EmptyState(stringResource(R.string.workspace_trash_empty_title), stringResource(R.string.workspace_trash_empty_body), Modifier.padding(padding), icon = LocusIcons.Trash)
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        item(key = "note") { SectionNote(stringResource(R.string.workspace_trash_note), Modifier.padding(bottom = Spacing.md)) }
        joinedItems(state.trash, key = { it.id }) { TrashRow(it, onRestore = { onRestore(it.id) }, onPurge = { purging = it.id }) }
    }
}

@Composable
private fun TrashRow(entry: TrashEntry, onRestore: () -> Unit, onPurge: () -> Unit) {
    val name = entry.originalPath.substringAfterLast('/')
    val what = stringResource(
        when (entry.reason) {
            TrashEntry.Reason.OVERWRITTEN -> R.string.workspace_trash_reason_overwritten
            TrashEntry.Reason.MOVED_OVER -> R.string.workspace_trash_reason_moved_over
            TrashEntry.Reason.MOVED_AWAY -> R.string.workspace_trash_reason_moved_away
            TrashEntry.Reason.DELETED -> R.string.workspace_trash_reason_deleted
        },
    )
    ListRow(
        title = entry.originalPath,
        subtitle = stringResource(R.string.workspace_trash_row_subtitle, what, relativeTime(entry.trashedAt)),
        // Paths and reasons get two lines; the actions are icons so the name keeps the row.
        titleMaxLines = 2,
        subtitleMaxLines = 2,
        leading = { FileTypeIcon(entry.originalPath, isDirectory = entry.isDirectory) },
        trailing = {
            IconButton(onClick = onRestore) { Icon(LocusIcons.Restore, contentDescription = stringResource(R.string.workspace_trash_restore, name), tint = MaterialTheme.colorScheme.primary) }
            IconButton(onClick = onPurge) { Icon(LocusIcons.Trash, contentDescription = stringResource(R.string.workspace_trash_delete_permanently, name), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        },
        strong = true,
    )
}

/** Empty trash, in the bar while there's something in it; it asks first, in Storage's words. */
@Composable
internal fun EmptyTrashAction(onEmpty: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    TextButton(onClick = { asking = true }) { Text(stringResource(R.string.workspace_trash_empty_all)) }
    SheetWhen(asking) {
        ConfirmSheet(
            title = stringResource(R.string.workspace_trash_empty_all_title),
            message = stringResource(R.string.workspace_trash_empty_all_message),
            confirmLabel = stringResource(R.string.workspace_trash_empty_all),
            tone = Tone.Critical,
            onConfirm = { asking = false; onEmpty() },
            onDismiss = { asking = false },
        )
    }
}
