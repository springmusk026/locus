package dev.locus.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Something a tool's result holds for the user only ([Part.ToolResult.extras]): shown in the chat's step
 * row, never in a provider request. Today these are pictures an MCP server returned that the chat's model
 * can't see, and pictures Locus didn't show (docs/design/mcp-connectors.md, "Pictures in replies"). Other
 * kinds (files, links) get a subclass of their own.
 */
@Serializable
sealed interface ToolExtra {
    /** A picture Locus kept a private copy of ([Part.Attachment.path]) and shows the user. */
    @Serializable
    @SerialName("picture")
    data class Picture(val image: Part.Attachment) : ToolExtra

    /** A picture the server returned that Locus didn't show, and why. */
    @Serializable
    @SerialName("picture_not_shown")
    data class PictureNotShown(val reason: NotShownReason) : ToolExtra
}

/** Why a picture a tool returned isn't shown. */
@Serializable
enum class NotShownReason {
    /** Over the size or pixel limit. */
    TOO_LARGE,

    /** Not valid base64, or bytes that don't decode. */
    BROKEN,

    /** A type Locus doesn't show (SVG, HTML, BMP, HEIF, AVIF, anything not PNG, JPEG, GIF or WebP). */
    UNSUPPORTED,

    /** More pictures in one result than Locus shows. */
    TOO_MANY,

    /** Locus couldn't keep a copy: the chat's room for them is full, the write failed, or there was no chat. */
    STORAGE_FULL,
}

/**
 * Pictures MCP servers returned that Locus kept (docs/design/mcp-connectors.md, "Pictures in replies"). They are told
 * apart from view_image's and the user's own by where Locus keeps them, a folder only Locus writes.
 */
object ConnectorPictures {
    /** Under the app's files: `connector-images/<chat id>/<sha256>.png|jpg`. */
    const val DIR = "connector-images"

    /** At most this many of them in the model's context at once; later ones are the user's only. */
    const val MAX_IN_CONTEXT = 20

    /** At most this many bytes of them in the model's context at once. */
    const val MAX_BYTES_IN_CONTEXT = 15L * 1024 * 1024

    /** Whether [a] is one of them. */
    fun isOne(a: Part.Attachment): Boolean = "/$DIR/" in a.path.replace('\\', '/')

    /** Those in [messages]' tool results that the model would get: how many, and their bytes. */
    fun inContext(messages: List<Message>): Pair<Int, Long> {
        val all = messages.flatMap { m -> m.parts.filterIsInstance<Part.ToolResult>().flatMap { r -> r.images.filter(::isOne) } }
        return all.size to all.sumOf { it.sizeBytes }
    }
}
