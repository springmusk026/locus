package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import kotlinx.coroutines.flow.Flow

/** "Move draft to…" (docs/design/move-draft.md): the chats it can go to, and moving it to one (null: a new chat). */
@Stable
internal class DraftMoveActions(val targets: Flow<List<DraftTarget>?>, val move: (to: String?) -> Unit)

/** The sheet behind the + sheet's "Move draft to…": a new chat first, then recent chats. */
@Composable
internal fun MoveDraftSheet(actions: DraftMoveActions, onDismiss: () -> Unit) {
    val targets by actions.targets.collectAsStateWithLifecycle(initialValue = null)
    MoveDraftSheetContent(targets, onPick = { to -> onDismiss(); actions.move(to) }, onDismiss = onDismiss)
}

/** [targets] null while they load. Picking a chat closes the sheet; the move then opens that chat. */
@Composable
internal fun MoveDraftSheetContent(targets: List<DraftTarget>?, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    LocusSheet(
        title = stringResource(R.string.chat_draft_move_title),
        subtitle = stringResource(R.string.chat_draft_move_subtitle),
        onDismiss = onDismiss,
    ) {
        CardGroup {
            ListRow(
                title = stringResource(R.string.chat_draft_move_new),
                subtitle = stringResource(R.string.chat_draft_move_new_hint),
                onClick = { onPick(null) },
                leading = { IconTile(LocusIcons.Add) },
            )
        }
        when {
            targets == null -> SectionNote(stringResource(R.string.chat_draft_move_loading))
            targets.isEmpty() -> SectionNote(stringResource(R.string.chat_draft_move_none))
            else -> {
                SectionLabel(stringResource(R.string.chat_draft_move_recent))
                CardGroup {
                    targets.forEachIndexed { i, t ->
                        if (i > 0) GroupDivider(inset = Insets.iconRow)
                        DraftTargetRow(t, onClick = { onPick(t.id) })
                    }
                }
                // A locked chat asks for the phone's lock when it opens, as it does from home.
                if (targets.any { it.redacted }) SectionNote(stringResource(R.string.chat_draft_move_locked_note))
            }
        }
    }
}

@Composable
private fun DraftTargetRow(target: DraftTarget, onClick: () -> Unit) {
    val title = when {
        target.redacted -> stringResource(R.string.chat_lock_hidden_title)
        target.title.isBlank() -> stringResource(R.string.chat_draft_move_untitled)
        else -> target.title
    }
    val subtitle = listOfNotNull(
        target.project,
        stringResource(R.string.chat_draft_move_has_draft).takeIf { target.hasDraft && !target.redacted },
    ).joinToString(" · ").ifEmpty { null }
    ListRow(
        title = title,
        subtitle = subtitle,
        onClick = onClick,
        leading = { IconTile(if (target.redacted) LocusIcons.Lock else LocusIcons.Chats) },
    )
}
