package dev.locus.feature.chat

import android.content.res.Resources
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.locus.core.designsystem.localizedApprovalSummary

/** The status line's words, and which event it is ([serial] counts them), so the same words twice are two events. */
internal data class ChatStatusLine(val text: String, val serial: Int)

/** The open chat's status line (#664): what [ChatStatusAnnouncer] last said, and Stop, which it needs to hear about. */
@Stable
internal class ChatStatusState {
    private val announcer = ChatStatusAnnouncer()
    private var fed: ChatRunMoment? = null

    var line by mutableStateOf<ChatStatusLine?>(null)
        private set

    /** The chat's Stop, as the screen last gave it. */
    var onStop: () -> Unit = {}

    /** Stop, heard first: the run's end then says Stopped. One instance, so what's given it doesn't change. */
    val stop: () -> Unit = {
        announcer.userStopped()
        onStop()
    }

    fun feed(moment: ChatRunMoment, now: Long, words: (ChatStatus) -> String) {
        if (moment == fed) return
        fed = moment
        announcer.next(moment, now)?.let { line = ChatStatusLine(words(it), (line?.serial ?: 0) + 1) }
    }
}

/**
 * Follows [state]'s run for the status line, from the first loaded state on (where the chat opened is not news).
 * [chatId] starts a new line for another chat shown in the same place; [ChatStatusState.stop] calls [onStop].
 */
@Composable
internal fun rememberChatStatus(chatId: String?, state: ChatUiState, onStop: () -> Unit): ChatStatusState {
    val status = remember(chatId) { ChatStatusState() }
    val resources = LocalResources.current
    val moment = if (state.loading) null else chatRunMoment(resources, state)
    // After every composition, so no moment is skipped (an effect keyed on it could be cancelled before it ran).
    SideEffect {
        status.onStop = onStop
        moment?.let { status.feed(it, SystemClock.uptimeMillis()) { s -> chatStatusText(resources, s) } }
    }
    return status
}

/** What [ChatStatusAnnouncer] compares, from the chat's state; the approval and error in the words the dock shows them. */
internal fun chatRunMoment(resources: Resources, state: ChatUiState): ChatRunMoment {
    val run = state.run
    val approval = run.pendingApproval
    return ChatRunMoment(
        running = run.running,
        replyKey = state.items.lastOrNull { it is ChatItem.Assistant }?.key,
        approvalKey = approval?.key,
        approvalSummary = approval?.let { shortReason(localizedApprovalSummary(resources, it.summary, it.summaryText, it.reasonTexts)) }.orEmpty(),
        questionKey = run.pendingQuestion?.let { "${it.chatId}/${it.callId}" },
        budgetPaused = run.budgetPause != null,
        error = run.error?.let { runErrorInWords(resources, it, run.failure, run.errorNote) },
    )
}

/** "Reply ready", "Locus needs your approval: Run: npm test", "Run failed: …", in the app's language. */
internal fun chatStatusText(resources: Resources, status: ChatStatus): String = when (status) {
    ChatStatus.ReplyReady -> resources.getString(R.string.chat_status_reply_ready)
    is ChatStatus.NeedsApproval ->
        if (status.summary.isBlank()) resources.getString(R.string.chat_status_approval_plain) else resources.getString(R.string.chat_status_approval, status.summary)
    ChatStatus.Question -> resources.getString(R.string.chat_status_question)
    is ChatStatus.Failed -> resources.getString(R.string.chat_status_failed, status.reason)
    ChatStatus.BudgetPaused -> resources.getString(R.string.chat_screen_budget_paused)
    ChatStatus.Stopped -> resources.getString(R.string.chat_status_stopped)
}

/**
 * The status line as TalkBack hears it, politely, wherever focus is: two tiny nodes that take turns holding the
 * line, so the same words again (a second reply) are new content on the other node and are read again. Nothing
 * shows; each node keeps a size, since a node without one leaves the accessibility tree.
 */
@Composable
internal fun ChatStatusRegion(status: ChatStatusState, modifier: Modifier = Modifier) {
    val line = status.line
    Row(modifier) {
        repeat(2) { slot ->
            val text = line?.takeIf { it.serial % 2 == slot }?.text
            Box(
                Modifier.size(STATUS_NODE_SIZE).semantics {
                    liveRegion = LiveRegionMode.Polite
                    if (text != null) contentDescription = text
                },
            )
        }
    }
}

private val STATUS_NODE_SIZE = 1.dp // design-exception: an undrawn node, sized only so TalkBack keeps it
