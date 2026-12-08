package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.agent.home.NotedSave
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText

/** Where a "Noted" save stands: Undo is offered only while the note or profile is as that save left it. */
enum class NotedStatus {
    /** Not checked yet, or still as the save left it: Undo and Edit. */
    Undoable,

    /** The user undid it here. */
    Undone,

    /** Changed since (edited, saved again, forgotten) or too old: Edit only. */
    Kept,
}

/**
 * What the "Noted" row under a reply can do (docs/design/learning.md): each save's status (by its call id), Undo,
 * Edit (opens Library → Memory at the note, or at About you), and a check of which can still be undone.
 */
internal class NotedActions(
    val status: Map<String, NotedStatus> = emptyMap(),
    val undo: (NotedSave) -> Unit = {},
    val edit: (NotedSave) -> Unit = {},
    val check: (List<NotedSave>) -> Unit = {},
)

/**
 * "Noted: prefers metric units · Undo · Edit": what a turn saved to memory or the user's profile, quietly under the
 * reply, so learning is visible and one tap from undone. Saved now, used from the next new chat.
 */
@Composable
internal fun NotedRows(item: ChatItem.Noted, actions: NotedActions, modifier: Modifier = Modifier) {
    LaunchedEffect(item.saves) { actions.check(item.saves) }
    Column(modifier.fillMaxWidth()) {
        val statuses = item.saves.map { actions.status[it.callId] ?: NotedStatus.Undoable }
        item.saves.forEachIndexed { i, save -> NotedRow(save, statuses[i], actions) }
        // Said once for the rows still in effect, under them, where the text starts.
        if (NotedStatus.Undoable in statuses) {
            SupportingText(
                stringResource(R.string.chat_noted_next_chat),
                Modifier.padding(start = IconSize.small + Spacing.md),
                maxLines = 2,
            )
        }
    }
}

@Composable
internal fun NotedRow(save: NotedSave, status: NotedStatus, actions: NotedActions) {
    val what = save.summary.ifBlank { save.topic.replace('-', ' ') }
    Row(
        // Starts where the reply's text starts, so the row reads as part of the reply.
        Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Icon(
            if (status == NotedStatus.Undone) LocusIcons.Restore else LocusIcons.Note,
            contentDescription = null,
            modifier = Modifier.size(IconSize.small),
            tint = if (status == NotedStatus.Undone) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
        )
        Column(Modifier.weight(1f).padding(vertical = Spacing.xs)) {
            Text(
                stringResource(
                    when {
                        status == NotedStatus.Undone -> R.string.chat_noted_undone
                        save.profile -> R.string.chat_noted_profile
                        else -> R.string.chat_noted_memory
                    },
                    what,
                ),
                style = LocusType.rowSupporting,
                color = if (status == NotedStatus.Undone) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            when (status) {
                NotedStatus.Undone -> R.string.chat_noted_undone_note
                NotedStatus.Kept -> R.string.chat_noted_kept_note
                NotedStatus.Undoable -> null
            }?.let { SupportingText(stringResource(it), maxLines = 2) }
        }
        if (status == NotedStatus.Undoable) {
            TextButton(onClick = { actions.undo(save) }) { Text(stringResource(R.string.chat_noted_undo)) }
        }
        if (status != NotedStatus.Undone) {
            TextButton(onClick = { actions.edit(save) }) { Text(stringResource(R.string.chat_noted_edit)) }
        }
    }
}
