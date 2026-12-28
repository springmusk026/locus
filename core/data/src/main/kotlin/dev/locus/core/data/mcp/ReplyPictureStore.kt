package dev.locus.core.data.mcp

import dev.locus.core.agent.publish.AiPictureMark
import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.data.images.AndroidImagePreparer
import dev.locus.core.model.ToolExtra
import javax.inject.Inject

/**
 * The pictures a chat's model returned in its reply (docs/design/reply-pictures.md), checked as an MCP server's are
 * ([PictureIntake]) and kept in the same folder ([ConnectorImages]), so deleting the chat takes them too. A PNG or JPEG
 * that decodes is kept as it came, at full size, since the user asked for it and paid for it; a WebP or GIF as the
 * re-encoded copy. Either gets the AI mark ([AiPictureMark]).
 */
class ReplyPictureStore(decoder: PictureDecoder, store: ConnectorImages) {
    @Inject constructor(preparer: AndroidImagePreparer, store: ConnectorImages) : this(PictureDecoder.of(preparer), store)

    private val intake = PictureIntake(decoder, store, ::whole)

    /** Picture [n] of a reply in chat [chatId]. */
    suspend fun keep(chatId: String, base64: String, n: Int): ToolExtra = when (val outcome = intake.keep(base64, n, chatId)) {
        is PictureIntake.Outcome.Kept -> ToolExtra.Picture(outcome.image)
        is PictureIntake.Outcome.NotShown -> ToolExtra.PictureNotShown(outcome.reason)
    }

    private fun whole(bytes: ByteArray, mimeType: String, prepared: PreparedImage): PreparedImage =
        if (mimeType == "image/png" || mimeType == "image/jpeg") {
            PreparedImage(AiPictureMark.mark(bytes), mimeType, prepared.sourceWidth, prepared.sourceHeight)
        } else {
            PreparedImage(AiPictureMark.mark(prepared.bytes), prepared.mimeType, prepared.width, prepared.height)
        }
}
