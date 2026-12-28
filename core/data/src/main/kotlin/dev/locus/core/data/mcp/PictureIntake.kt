package dev.locus.core.data.mcp

import dev.locus.core.agent.tools.ImageFiles
import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.Part
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Checks one untrusted picture sent as base64 and keeps a copy in [store]: an MCP server's ([McpPictures]) or one in a
 * model's reply ([ReplyPictureStore]). Its size is checked on the base64 before decoding, its type comes from its bytes
 * alone, its pixels are counted from its header, and it must decode. [copies] makes what may be kept of the picture's own
 * bytes, their type and the re-encoded copy, best first: the first that fits in the chat's space is kept.
 */
internal class PictureIntake(
    private val decoder: PictureDecoder,
    private val store: ConnectorImages?,
    private val copies: (bytes: ByteArray, mimeType: String, prepared: PreparedImage) -> List<PreparedImage> = { _, _, prepared -> listOf(prepared) },
) {
    sealed interface Outcome {
        class Kept(val image: Part.Attachment) : Outcome
        class NotShown(val reason: NotShownReason) : Outcome
    }

    /** Picture [n], from its base64 [data]: kept for chat [chatId], or why not. */
    suspend fun keep(data: String, n: Int, chatId: String?): Outcome =
        if (data.length > McpPictures.MAX_BASE64_CHARS) Outcome.NotShown(NotShownReason.TOO_LARGE) else checked(McpPictures.base64(data), n, chatId)

    private suspend fun checked(bytes: ByteArray?, n: Int, chatId: String?): Outcome = when {
        bytes == null -> Outcome.NotShown(NotShownReason.BROKEN)
        bytes.size > McpPictures.MAX_PICTURE_BYTES -> Outcome.NotShown(NotShownReason.TOO_LARGE)
        else -> ImageFiles.sniff(bytes.copyOf(minOf(bytes.size, ImageFiles.HEAD_BYTES)))?.takeIf { it in McpPictures.SHOWN }
            ?.let { kept(bytes, it, n, chatId) }
            ?: Outcome.NotShown(NotShownReason.UNSUPPORTED)
    }

    private suspend fun kept(bytes: ByteArray, mimeType: String, n: Int, chatId: String?): Outcome {
        val prepared = DECODING.withLock { withContext(Dispatchers.IO) { prepare(bytes, mimeType) } }
        return when (prepared) {
            is Prepared.Refused -> Outcome.NotShown(prepared.reason)
            is Prepared.Ready -> prepared.copies.firstNotNullOfOrNull { saved(it, n, chatId) } ?: Outcome.NotShown(whyNotKept(prepared.copies.last(), chatId))
        }
    }

    private suspend fun saved(image: PreparedImage, n: Int, chatId: String?): Outcome.Kept? = chatId?.let { store?.save(it, image) }?.let { file ->
        // Locus's own name: nothing the server sent becomes a name or a path.
        val name = "image-$n" + if (image.mimeType == "image/png") ".png" else ".jpg"
        Outcome.Kept(Part.Attachment(name, image.mimeType, file.path, name, image.bytes.size.toLong(), image.width, image.height))
    }

    private suspend fun whyNotKept(smallest: PreparedImage, chatId: String?): NotShownReason =
        if (chatId != null && store?.full(chatId, smallest) == true) NotShownReason.CHAT_FULL else NotShownReason.STORAGE_FULL

    private sealed interface Prepared {
        class Ready(val copies: List<PreparedImage>) : Prepared
        class Refused(val reason: NotShownReason) : Prepared
    }

    /** Its size from the header first: a picture over [McpPictures.MAX_PIXELS] is refused before any pixel is decoded. */
    private fun prepare(bytes: ByteArray, mimeType: String): Prepared {
        val size = runCatching { decoder.size(bytes) }.getOrNull()
        return when {
            size == null -> Prepared.Refused(NotShownReason.BROKEN)
            size.first.toLong() * size.second > McpPictures.MAX_PIXELS -> Prepared.Refused(NotShownReason.TOO_LARGE)
            // Anything thrown, an OutOfMemoryError included, costs this picture only.
            else -> runCatching {
                val prepared = decoder.prepare(bytes, mimeType)
                if (prepared.bytes.size > ImageFiles.MAX_BYTES) Prepared.Refused(NotShownReason.TOO_LARGE) else Prepared.Ready(copies(bytes, mimeType, prepared))
            }.getOrElse { Prepared.Refused(if (it is OutOfMemoryError) NotShownReason.TOO_LARGE else NotShownReason.BROKEN) }
        }
    }

    private companion object {
        /** One picture decodes at a time, across every call and reply. */
        val DECODING = Mutex()
    }
}
