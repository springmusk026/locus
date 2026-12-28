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
 * alone, its pixels are counted from its header, and it must decode. [finish] makes what is kept of the picture's own
 * bytes, their type and the re-encoded copy.
 */
internal class PictureIntake(
    private val decoder: PictureDecoder,
    private val store: ConnectorImages?,
    private val finish: (bytes: ByteArray, mimeType: String, prepared: PreparedImage) -> PreparedImage = { _, _, prepared -> prepared },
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
        val image = (prepared as? Prepared.Ready)?.image
        val file = if (image == null) null else chatId?.let { store?.save(it, image) }
        // Locus's own name: nothing the server sent becomes a name or a path.
        val name = "image-$n" + if (image?.mimeType == "image/png") ".png" else ".jpg"
        return when {
            prepared is Prepared.Refused -> Outcome.NotShown(prepared.reason)
            image == null || file == null -> Outcome.NotShown(NotShownReason.STORAGE_FULL)
            else -> Outcome.Kept(Part.Attachment(name, image.mimeType, file.path, name, image.bytes.size.toLong(), image.width, image.height))
        }
    }

    private sealed interface Prepared {
        class Ready(val image: PreparedImage) : Prepared
        class Refused(val reason: NotShownReason) : Prepared
    }

    /** Its size from the header first: a picture over [McpPictures.MAX_PIXELS] is refused before any pixel is decoded. */
    private fun prepare(bytes: ByteArray, mimeType: String): Prepared {
        val size = runCatching { decoder.size(bytes) }.getOrNull()
        return when {
            size == null -> Prepared.Refused(NotShownReason.BROKEN)
            size.first.toLong() * size.second > McpPictures.MAX_PIXELS -> Prepared.Refused(NotShownReason.TOO_LARGE)
            // Anything thrown, an OutOfMemoryError included, costs this picture only.
            else -> runCatching { decoder.prepare(bytes, mimeType) }.fold(
                onSuccess = { if (it.bytes.size > ImageFiles.MAX_BYTES) Prepared.Refused(NotShownReason.TOO_LARGE) else Prepared.Ready(finish(bytes, mimeType, it)) },
                onFailure = { Prepared.Refused(if (it is OutOfMemoryError) NotShownReason.TOO_LARGE else NotShownReason.BROKEN) },
            )
        }
    }

    private companion object {
        /** One picture decodes at a time, across every call and reply. */
        val DECODING = Mutex()
    }
}
