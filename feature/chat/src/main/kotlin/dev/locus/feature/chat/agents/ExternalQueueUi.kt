package dev.locus.feature.chat.agents

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalQueued
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.QueuedAction
import dev.locus.feature.chat.QueuedBubble
import dev.locus.feature.chat.R
import dev.locus.feature.chat.SentAttachments
import dev.locus.feature.chat.voice.MicTurn

/**
 * The queued message being changed in the composer ([editing], its id), and the box's text set aside meanwhile
 * ([stashed]), as a Locus chat's queued-message edit.
 */
@Stable
internal class QueueEdit(editing: MutableState<String?>, stashed: MutableState<String?>) {
    var editing by editing
    var stashed by stashed

    /** Puts [item]'s text in the box ([setText]), the box's own text ([box], as it is now) set aside. */
    fun begin(item: ExternalQueued, box: () -> String, setText: (String) -> Unit) {
        // The words being said were said for the text that's in the box now.
        MicTurn.giveWay()
        if (editing == null) stashed = box()
        editing = item.id
        setText(item.text)
    }

    /** Stops editing; the text set aside comes back. */
    fun end(setText: (String) -> Unit) {
        MicTurn.giveWay()
        setText(stashed.orEmpty())
        editing = null
        stashed = null
    }

    /** The message went meanwhile: the typed text stays (to send as a new one), the set-aside text after it. */
    fun drop(box: String, setText: (String) -> Unit) {
        val kept = stashed?.takeIf { it.isNotBlank() && it != box }
        // Over before the box is set: what's in it is the draft again ([draft]).
        editing = null
        stashed = null
        setText(if (kept == null) box else if (box.isBlank()) kept else "$box\n\n$kept")
    }

    /** The chat's draft while the box holds [box]: the text set aside during an edit, as the edit's words belong to the queued message. */
    fun draft(box: String): String = if (editing != null) stashed.orEmpty() else box
}

@Composable
internal fun rememberQueueEdit(): QueueEdit {
    val editing = rememberSaveable { mutableStateOf<String?>(null) }
    val stashed = rememberSaveable { mutableStateOf<String?>(null) }
    return remember { QueueEdit(editing, stashed) }
}

/** What a queued bubble's buttons do, and which one is being edited. */
@Immutable
internal class QueueRowActions(
    val editing: String? = null,
    val onEdit: (ExternalQueued) -> Unit = {},
    val onRemove: (String) -> Unit = {},
    val onSendNow: (String) -> Unit = {},
)

/**
 * A queued message as the normal chat's pending bubble: when it goes, and Edit, Remove and Send now (or Stop & send)
 * while it's still Locus's; TalkBack reads it as one ("Queued 2 of 3: …"), its buttons as actions.
 */
@Composable
internal fun QueuedLine(row: ExternalRow.Queued, agentName: String, actions: QueueRowActions) {
    val item = row.item
    val label = when (row.wait) {
        QueuedWait.TURN -> stringResource(R.string.external_queued_turn, agentName)
        QueuedWait.START -> stringResource(R.string.external_queued_start, agentName)
        QueuedWait.STEERED -> stringResource(R.string.external_queued_steered, agentName)
        QueuedWait.HELD -> stringResource(R.string.chat_screen_queued_idle)
    }
    val buttons = buildList {
        if (item.steer == ExternalQueued.Steer.LOCAL) {
            add(QueuedAction(stringResource(R.string.chat_screen_edit)) { actions.onEdit(item) })
            add(QueuedAction(stringResource(R.string.external_queued_remove)) { actions.onRemove(item.id) })
        }
        when (row.sendNow) {
            QueuedSendNow.STEER -> add(QueuedAction(stringResource(R.string.external_queued_send_now)) { actions.onSendNow(item.id) })
            QueuedSendNow.STOP_AND_SEND -> add(QueuedAction(stringResource(R.string.external_queued_stop_send)) { actions.onSendNow(item.id) })
            null -> Unit
        }
    }
    val words = item.text.ifBlank { item.attachments.joinToString(", ") { it.name } }
    QueuedBubble(
        text = item.text,
        label = label,
        editing = actions.editing == item.id,
        actions = buttons,
        description = stringResource(R.string.external_queued_description, row.position, row.total, words, label),
        actionsBelow = true,
    ) {
        if (item.attachments.isNotEmpty()) SentAttachments(item.attachments.map { it.asPart() })
    }
}

/**
 * Queued messages that weren't sent (Stop, an error, the agent ending, a restart): the normal chat's banner, with Send
 * and Discard. Not while a message that didn't reach the agent has its own banner (its Send takes these too).
 */
@Composable
internal fun QueueNotSentBanner(state: ExternalChatState, actions: ExternalQueueActions, onDiscard: () -> Unit) {
    val count = state.queue.count { it.steer != ExternalQueued.Steer.SENDING }
    if (!state.showsQueueBanner || count == 0) return
    Banner(pluralStringResource(R.plurals.chat_screen_queued_not_sent, count, count), Tone.Brand, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs), actionsBelow = true) {
        TextButton(onClick = { onDiscard(); actions.discard() }) { Text(stringResource(R.string.chat_screen_discard)) }
        TextButton(onClick = actions.send) { Text(stringResource(R.string.chat_screen_send)) }
    }
}

/**
 * The queue is held and nothing else speaks for it: not while a turn runs or starts, nor beside the Not sent banner or
 * an error's Retry (the queue goes after the retried message).
 */
private val ExternalChatState.showsQueueBanner: Boolean
    get() {
        val idle = !working && !connecting
        val noOtherBanner = unsent == null && queued == null && failed == null
        return queueHeld && idle && noOtherBanner
    }

/** A queued message is being changed in the composer: say so, with a way out (Back too). */
@Composable
internal fun EditingQueuedBanner(edit: QueueEdit, onStop: () -> Unit) {
    BackHandler(enabled = edit.editing != null, onBack = onStop)
    if (edit.editing == null) return
    Banner(
        stringResource(R.string.chat_screen_editing_queued_body),
        Tone.Brand,
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        title = stringResource(R.string.chat_screen_editing_queued_title),
    ) {
        IconButton(onClick = onStop) { Icon(LocusIcons.Close, contentDescription = stringResource(R.string.chat_screen_stop_editing)) }
    }
}

/**
 * Says "Queued" when a message joins the queue and "Sent" when queued messages reach the agent, politely, without
 * moving TalkBack's focus. Ends an edit whose message went meanwhile.
 */
@Composable
internal fun QueueAnnouncer(state: ExternalChatState, agentName: String, edit: QueueEdit, box: String, setText: (String) -> Unit) {
    val ids = state.queue.map { it.id }
    val users = state.transcript.items.count { it is ExternalItem.User }
    var before by remember { mutableStateOf(ids to users) }
    var said by remember { mutableStateOf("") }
    val queuedWord = stringResource(R.string.external_queued_announce, agentName)
    val sentWord = stringResource(R.string.external_sent_announce, agentName)
    LaunchedEffect(ids, users) {
        val (oldIds, oldUsers) = before
        when {
            ids.any { it !in oldIds } -> said = queuedWord
            oldIds.any { it !in ids } && users > oldUsers -> said = sentWord
        }
        before = ids to users
        // The message being edited went (or was steered): nothing left to change.
        val editing = edit.editing
        if (editing != null && state.queue.none { it.id == editing && it.steer == ExternalQueued.Steer.LOCAL }) edit.drop(box, setText)
    }
    Box(
        Modifier.semantics {
            liveRegion = LiveRegionMode.Polite
            contentDescription = said
        },
    )
}
