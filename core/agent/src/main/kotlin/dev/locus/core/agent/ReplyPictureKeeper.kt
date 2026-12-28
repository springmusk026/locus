package dev.locus.core.agent

import dev.locus.core.llm.ChatEvent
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
 * One attempt's pictures (docs/design/reply-pictures.md): each is checked and kept by the [store] as it arrives, so its
 * data is never held until the reply ends, and a reply stopped after one still shows it. [conversationId] null (a side
 * job's request): nothing is kept.
 */
internal class ReplyPictureKeeper(private val store: TranscriptStore, private val conversationId: String?) {
    private val kept = mutableListOf<ToolExtra>()

    /** What the reply has said so far, for one that is stopped. */
    private val said = StringBuilder()

    val part: Part.ReplyPictures? get() = if (kept.isEmpty()) null else Part.ReplyPictures(kept.toList())

    suspend fun seen(event: ChatEvent) {
        when (event) {
            is ChatEvent.TextDelta -> said.append(event.text)
            is ChatEvent.Picture -> conversationId?.let { add(it, event) }
            else -> Unit
        }
    }

    private suspend fun add(chat: String, picture: ChatEvent.Picture) {
        val data = picture.base64
        val outcome = when {
            kept.size >= ReplyPictures.MAX -> ToolExtra.PictureNotShown(NotShownReason.TOO_MANY)
            data == null -> ToolExtra.PictureNotShown(NotShownReason.ADDRESS_ONLY)
            // A Stop meanwhile waits for it: a picture that came whole is one the reply has.
            else -> withContext(NonCancellable) { store.keepPicture(chat, data, kept.size + 1) }
        }
        // The same picture sent twice is one picture: a kept file is named by its content.
        val twice = outcome is ToolExtra.Picture && kept.any { it is ToolExtra.Picture && it.image.path == outcome.image.path }
        if (!twice) kept += outcome
    }

    /**
     * The reply as stored when it is stopped after a picture came: the picture and the words so far, since the picture
     * was paid for. Null without one: then the words stay a half-written reply (docs/design/half-replies.md).
     */
    fun stopped(id: String, at: Long, servedBy: Pair<String?, String?>): Message? {
        val chat = conversationId?.takeIf { kept.any { it is ToolExtra.Picture } } ?: return null
        val parts = listOfNotNull(said.toString().takeIf { it.isNotBlank() }?.let { Part.Text(it) }, part)
        return Message(id, chat, Role.ASSISTANT, parts, at, reply = ReplyInfo(servedBy.first, servedBy.second))
    }
}
