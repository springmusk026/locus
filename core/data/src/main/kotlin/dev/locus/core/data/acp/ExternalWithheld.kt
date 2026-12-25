package dev.locus.core.data.acp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * The agent's commands that aren't sent where a chat runs ([PhoneModes.withheld]), for its [ExternalAgentSession]: a message
 * that is one stays in the chat with why under it. [saved]: the transcript and the queue changed. Nothing is held back
 * without [phoneModes].
 */
internal class ExternalWithheld(
    private val state: MutableStateFlow<ExternalChatState>,
    private val phoneModes: PhoneModes?,
    private val clock: () -> Long,
    private val saved: () -> Unit,
) {
    init {
        // Queued before Locus withheld them: said now, so they don't take the next message down with them.
        val kept = state.value.queue.filter { isOne(it.text) }
        kept.forEach { q -> state.update { it.removed(q.id).notSent(q.text, q.at, q.attachments) } }
        if (kept.isNotEmpty()) saved()
    }

    private fun isOne(text: String) = phoneModes?.withheldIn(text) != null

    /**
     * Whether [text] is such a command: it's shown, not sent. While an earlier session's messages still load it waits like
     * any message, and [or] stops it: a bubble now would keep them out.
     */
    fun keeps(text: String, attachments: List<ExternalAttachment> = emptyList()): Boolean {
        if (!isOne(text) || state.value.earlier) return false
        state.update { it.notSent(text, clock(), attachments) }
        saved()
        return true
    }

    /** [message] as a turn, by [send]; one that reads as such a command as a whole (kept from before, or joined) ends here instead. */
    suspend fun or(message: ExternalUnsent, send: suspend (ExternalUnsent) -> AcpStopReason): AcpStopReason {
        if (!isOne(message.wire)) return send(message)
        state.update { it.copy(transcript = it.transcript.noted(ExternalItem.Notice.Kind.REVIEW_NOT_SENT)) }
        return AcpStopReason.END_TURN
    }

    /** The user's [text] as a bubble, and why it isn't sent. The turn that may be running, the queue and the plan stay as they are. */
    private fun ExternalChatState.notSent(text: String, at: Long, attachments: List<ExternalAttachment>): ExternalChatState =
        copy(transcript = transcript.add({ ExternalItem.User(it, text, at, attachments) }, "u").notice(ExternalItem.Notice.Kind.REVIEW_NOT_SENT))
}
