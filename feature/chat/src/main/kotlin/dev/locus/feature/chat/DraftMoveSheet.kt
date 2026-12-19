package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import dev.locus.core.designsystem.SearchField
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.ui.rememberUnlock

/**
 * The sheet behind the + sheet's "Move draft to…": a new chat first, then recent chats. A locked chat listed unnamed
 * asks for the phone's lock first, with the sheet still open; the draft moves only once it's unlocked, and backing
 * out of the prompt leaves everything as it was.
 */
@Composable
internal fun MoveDraftSheet(actions: DraftMoveActions, onDismiss: () -> Unit) {
    val targets by actions.targets.collectAsStateWithLifecycle(initialValue = null)
    val shown by rememberUpdatedState(targets)
    // Saved: the phone's lock may answer after the activity was recreated, and the draft still moves then.
    var unlocking by rememberSaveable { mutableStateOf<String?>(null) }
    val move = { to: String? -> onDismiss(); actions.move(to) }
    val unlock = actions.appLock?.let { lock ->
        rememberUnlock(
            lock,
            stringResource(R.string.chat_draft_move_unlock),
            onSucceeded = { unlocking?.let { to -> unlocking = null; move(to) } },
            onCancel = { unlocking = null },
        )
    }
    MoveDraftSheetContent(
        targets,
        onPick = { to ->
            val locked = to != null && shown?.firstOrNull { it.id == to }?.redacted == true
            if (locked && unlock != null) {
                unlocking = to
                unlock.launcher.launch()
            } else {
                move(to)
            }
        },
        onDismiss = onDismiss,
    )
}

/**
 * [targets] null while they load. Picking a chat closes the sheet; the move then opens that chat. A search field
 * narrows the list ([DraftMoves.filter]); [initialQuery] is for previews.
 */
@Composable
internal fun MoveDraftSheetContent(targets: List<DraftTarget>?, onPick: (String?) -> Unit, onDismiss: () -> Unit, initialQuery: String = "") {
    var query by rememberSaveable { mutableStateOf(initialQuery) }
    LocusSheet(
        title = stringResource(R.string.chat_draft_move_title),
        subtitle = stringResource(R.string.chat_draft_move_subtitle),
        onDismiss = onDismiss,
    ) {
        CardGroup {
            ListRow(
                title = stringResource(R.string.chat_draft_move_new),
                subtitle = stringResource(R.string.chat_draft_move_new_hint),
                subtitleMaxLines = 2,
                onClick = { onPick(null) },
                leading = { IconTile(LocusIcons.Add) },
            )
        }
        when {
            targets == null -> SectionNote(stringResource(R.string.chat_draft_move_loading))
            targets.isEmpty() -> SectionNote(stringResource(R.string.chat_draft_move_none))
            else -> DraftTargetList(targets, query, onQueryChange = { query = it }, onPick = onPick)
        }
    }
}

@Composable
private fun DraftTargetList(targets: List<DraftTarget>, query: String, onQueryChange: (String) -> Unit, onPick: (String) -> Unit) {
    SearchField(query, onQueryChange, placeholder = stringResource(R.string.chat_draft_move_search))
    val shown = remember(targets, query) { DraftMoves.filter(targets, query) }
    if (shown.isEmpty()) {
        SectionNote(stringResource(R.string.chat_draft_move_no_match, query.trim()))
        return
    }
    SectionLabel(stringResource(if (query.isBlank()) R.string.chat_draft_move_recent else R.string.chat_draft_move_matching))
    CardGroup {
        shown.forEachIndexed { i, t ->
            if (i > 0) GroupDivider(inset = Insets.iconRow)
            DraftTargetRow(t, onClick = { onPick(t.id) })
        }
    }
    // A locked chat asks for the phone's lock before the draft moves into it.
    if (shown.any { it.redacted }) SectionNote(stringResource(R.string.chat_draft_move_locked_note))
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
        subtitleMaxLines = 2,
        titleMaxLines = 2,
        onClick = onClick,
        leading = { IconTile(if (target.redacted) LocusIcons.Lock else LocusIcons.Chats) },
    )
}

/**
 * What the chat does once its composer handled a draft event: a draft moved away opens the chat it went to, and one
 * undone opens the chat it came back to (back to it when it's further down, as it normally is).
 */
@Composable
internal fun rememberDraftEvents(viewModel: ChatViewModel, open: (String) -> Unit): (DraftEvent) -> Unit {
    val opener by rememberUpdatedState(open)
    return remember(viewModel) {
        { event ->
            viewModel.draftEventDone(event)
            when (event) {
                is DraftEvent.MovedAway -> opener(event.to)
                is DraftEvent.Replaced -> opener(event.back)
                is DraftEvent.Arrived -> Unit
            }
        }
    }
}
