package dev.locus.feature.chat

import android.content.res.Resources
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.locus.core.designsystem.localizedApprovalSummary
import kotlinx.coroutines.delay

/** The status line's words, and which event it is ([serial] counts them), so the same words twice are two events. */
internal data class ChatStatusLine(val text: String, val serial: Int)

/** The open chat's status line (#664): what [ChatStatusAnnouncer] last said, and Stop, which it needs to hear about. */
@Stable
internal class ChatStatusState {
    private val announcer = ChatStatusAnnouncer()
    private var fed: ChatRunMoment? = null
    private var serial = 0

    /** What a rotation must keep: the announcer's memory (which has the last moment fed), the line count and the line itself. */
    internal fun save(): HashMap<String, Any?> = hashMapOf("announcer" to announcer.save(), "serial" to serial, "text" to line?.text, "lineSerial" to line?.serial)

    /** Takes back what [save] gave; false (nothing changed) when [saved] isn't that. */
    @Suppress("UNCHECKED_CAST")
    internal fun restore(saved: Map<String, Any?>): Boolean {
        val ok = (saved["serial"] as? Int) != null && announcer.restore(saved["announcer"] as? Map<String, Any?> ?: emptyMap())
        if (ok) {
            fed = announcer.lastMoment
            serial = saved["serial"] as Int
            line = (saved["text"] as? String)?.let { ChatStatusLine(it, saved["lineSerial"] as Int) }
        }
        return ok
    }

    var line by mutableStateOf<ChatStatusLine?>(null)
        private set

    /** The chat's Stop, as the screen last gave it. */
    var onStop: () -> Unit = {}

    /** Stop, heard first: the run's end then says Stopped. One instance, so what's given it doesn't change. */
    val stop: () -> Unit = {
        userStopped()
        onStop()
    }

    /** A Stop that doesn't go through [stop] (the budget card's): the run's end says Stopped. */
    fun userStopped() = announcer.userStopped()

    /** Empties line [serial] once it has been read, unless a newer line has replaced it. */
    fun clear(serial: Int) {
        if (line?.serial == serial) line = null
    }

    fun feed(moment: ChatRunMoment, now: Long, words: (ChatStatus) -> String) {
        if (moment == fed) return
        fed = moment
        announcer.next(moment, now)?.let { line = ChatStatusLine(words(it), ++serial) }
    }
}

/**
 * Keeps a [ChatStatusState] through a rotation (and the process ending) for [chatId]'s screen (#700): a run that ends
 * meanwhile is then a change the restored state announces, not where the chat "opened". Another chat's saved state isn't taken.
 */
internal fun chatStatusSaver(chatId: String?): Saver<ChatStatusState, Any> = Saver(
    save = { hashMapOf("chatId" to chatId, "state" to it.save()) },
    restore = { saved -> restoredStatus(chatId, saved) },
)

@Suppress("UNCHECKED_CAST")
private fun restoredStatus(chatId: String?, saved: Any): ChatStatusState? {
    val parts = saved as? Map<String, Any?>
    val data = parts?.get("state") as? Map<String, Any?>
    val ours = parts != null && parts.containsKey("chatId") && parts["chatId"] == chatId && data != null
    return if (ours) ChatStatusState().takeIf { it.restore(data.orEmpty()) } else null
}

/**
 * Follows [state]'s run for the status line, from the first loaded state on (where the chat opened is not news).
 * [chatId] starts a new line for another chat shown in the same place; [ChatStatusState.stop] calls [onStop].
 */
@Composable
internal fun rememberChatStatus(chatId: String?, state: ChatUiState, modelSilent: Boolean = false, onStop: () -> Unit): ChatStatusState {
    val status = rememberSaveable(chatId, saver = chatStatusSaver(chatId)) { ChatStatusState() }
    val resources = LocalResources.current
    val moment = if (state.loading) null else chatRunMoment(resources, state).copy(modelSilent = modelSilent)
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
    ChatStatus.ModelSilent -> resources.getString(R.string.chat_silent_title)
    ChatStatus.Stopped -> resources.getString(R.string.chat_status_stopped)
}

/**
 * The status line as TalkBack hears it, politely, wherever focus is: two tiny nodes that take turns holding the
 * line, so the same words again (a second reply) are new content on the other node and are read again. Nothing
 * shows; each node keeps a size, since a node without one leaves the accessibility tree. A line is emptied
 * [STATUS_CLEAR_MS] after it's set, so swiping through the screen doesn't stop on an invisible node with old news.
 */
@Composable
internal fun ChatStatusRegion(status: ChatStatusState, modifier: Modifier = Modifier) {
    val line = status.line
    // Keyed on the line's serial: a newer line restarts the wait, and the older one's timer can't clear it.
    LaunchedEffect(line?.serial) {
        val shown = line?.serial ?: return@LaunchedEffect
        delay(STATUS_CLEAR_MS)
        status.clear(shown)
    }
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

/** How long a status line stays on its node once set: time for TalkBack to read it politely. */
internal const val STATUS_CLEAR_MS = 5_000L

private val STATUS_NODE_SIZE = 1.dp // design-exception: an undrawn node, sized only so TalkBack keeps it
