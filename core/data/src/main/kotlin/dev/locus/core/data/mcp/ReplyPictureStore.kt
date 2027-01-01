package dev.locus.core.data.mcp

import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.data.images.AndroidImagePreparer
import dev.locus.core.integrations.publish.AiPictureMark
import dev.locus.core.model.ToolExtra
import javax.inject.Inject

/**
 * The pictures a chat's model returned in its reply (docs/design/reply-pictures.md), checked as an MCP server's are
 * ([PictureIntake]) and kept in the same folder ([ConnectorImages]), so deleting the chat takes them too. A PNG or JPEG
 * that decodes is kept as it came, at full size, since the user asked for it and paid for it. The re-encoded copy is kept
 * for a WebP or GIF, for one its EXIF data turns (not every viewer does), and when the original no longer fits in the
 * chat's space. Either gets the AI mark ([AiPictureMark]).
 */
class ReplyPictureStore(decoder: PictureDecoder, store: ConnectorImages) {
    @Inject constructor(preparer: AndroidImagePreparer, store: ConnectorImages) : this(PictureDecoder.of(preparer), store)

    private val intake = PictureIntake(decoder, store, ::copies)

    /** Picture [n] of a reply in chat [chatId]. */
    suspend fun keep(chatId: String, base64: String, n: Int): ToolExtra = when (val outcome = intake.keep(base64, n, chatId)) {
        is PictureIntake.Outcome.Kept -> ToolExtra.Picture(outcome.image)
        is PictureIntake.Outcome.NotShown -> ToolExtra.PictureNotShown(outcome.reason)
    }

    /** The picture as it came when it can stay so ([AndroidImagePreparer] says what it had to turn upright), then the re-encoded copy. */
    private fun copies(bytes: ByteArray, mimeType: String, prepared: PreparedImage): List<PreparedImage> {
        val whole = (mimeType == "image/png" || mimeType == "image/jpeg") && !prepared.turned
        return listOfNotNull(
            if (whole) PreparedImage(AiPictureMark.mark(bytes), mimeType, prepared.sourceWidth, prepared.sourceHeight) else null,
            PreparedImage(AiPictureMark.mark(prepared.bytes), prepared.mimeType, prepared.width, prepared.height),
        )
    }
}
