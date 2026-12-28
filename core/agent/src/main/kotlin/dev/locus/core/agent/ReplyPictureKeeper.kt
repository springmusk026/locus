package dev.locus.core.agent

import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.StreamTooLargeException
import dev.locus.core.model.Message
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.Part
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.ReplyPictures
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * The pictures of a step's reply in chat [conversationId], of its last attempt ([startOver]; docs/design/reply-pictures.md):
 * each is checked and kept by the [store] as it arrives, so its data is never held until the reply ends, and a reply
 * that stopped or failed after one still shows it.
 */
internal class ReplyPictureKeeper(private val store: TranscriptStore, val conversationId: String) {
    private val kept = mutableListOf<ToolExtra>()

    /** What the reply has said so far, for one that ends unfinished. */
    private val said = StringBuilder()

    val part: Part.ReplyPictures? get() = if (kept.isEmpty()) null else Part.ReplyPictures(kept.toList())

    /** Another attempt begins: what the one before it had is no part of this reply. */
    fun startOver() {
        kept.clear()
        said.clear()
    }

    /** [e] as the run treats it: a reply too large to read isn't asked for again once a picture came, since it would be paid for again. */
    fun failed(e: LlmException): LlmException = if (kept.isNotEmpty() && e.cause is StreamTooLargeException) e.asFinal() else e

    suspend fun seen(event: ChatEvent) {
        when (event) {
            is ChatEvent.TextDelta -> said.append(event.text)
            is ChatEvent.Picture -> add(event)
            else -> Unit
        }
    }

    private suspend fun add(picture: ChatEvent.Picture) {
        val data = picture.base64
        val outcome = when {
            kept.size >= ReplyPictures.MAX -> ToolExtra.PictureNotShown(NotShownReason.TOO_MANY)
            data == null -> ToolExtra.PictureNotShown(NotShownReason.ADDRESS_ONLY)
            // A Stop meanwhile waits for it: a picture that came whole is one the reply has.
            else -> withContext(NonCancellable) { store.keepPicture(conversationId, data, kept.size + 1) }
        }
        // The same picture sent twice is one picture: a kept file is named by its content.
        val twice = outcome is ToolExtra.Picture && kept.any { it is ToolExtra.Picture && it.image.path == outcome.image.path }
        if (!twice) kept += outcome
    }

    /**
     * The reply as stored when it is stopped, or fails for good, after a picture came: the picture and the words so far,
     * since the picture was paid for. Null without one: then the words stay a half-written reply (docs/design/half-replies.md).
     */
    fun unfinished(id: String, at: Long, servedBy: Pair<String?, String?>): Message? {
        if (kept.none { it is ToolExtra.Picture }) return null
        val parts = listOfNotNull(said.toString().takeIf { it.isNotBlank() }?.let { Part.Text(it) }, part)
        return Message(id, conversationId, Role.ASSISTANT, parts, at, reply = ReplyInfo(servedBy.first, servedBy.second))
    }
}
