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

    /** The chat's room for these pictures is full, or the copy couldn't be written. */
    STORAGE_FULL,
}
