package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.shownChatTitle
import kotlinx.coroutines.flow.StateFlow
import dev.locus.core.designsystem.R as DesignR

/** A draft was just moved here from [fromTitle]'s chat (null: untitled, or locked and not to be named): offer Undo once. */
internal data class DraftUndoOffer(val fromTitle: String?)

/** Undo for a draft moved into this chat (docs/design/move-draft.md): the [offer] to show, and what the message does. */
@androidx.compose.runtime.Stable
internal class DraftUndoActions(
    val offer: StateFlow<DraftUndoOffer?>,
    val shown: (DraftUndoOffer) -> Unit,
    /** Undo, with what the box holds now. */
    val undo: (box: String) -> Unit,
    /** The message went without Undo. */
    val dismissed: () -> Unit,
)

/**
 * "Draft moved here from …" with Undo, in the chat's own message host ([feedback]), once per move. [box] reads what
 * the composer holds when Undo is tapped. Undo is there only while the message shows: once it goes, the move stays.
 */
@Composable
internal fun DraftUndoMessage(actions: DraftUndoActions, feedback: LocusFeedback, box: () -> String) {
    val offer by actions.offer.collectAsStateWithLifecycle()
    val readBox by rememberUpdatedState(box)
    val named = offer?.fromTitle?.let { stringResource(R.string.chat_draft_moved_here, shownChatTitle(it)) }
    val message = named ?: stringResource(R.string.chat_draft_moved_here_other)
    val undo = stringResource(DesignR.string.common_undo)
    LaunchedEffect(offer) {
        val shown = offer ?: return@LaunchedEffect
        feedback.show(message, Tone.Neutral, undo, onAction = { actions.undo(readBox()) }, onDismiss = actions.dismissed)
        actions.shown(shown)
    }
}
