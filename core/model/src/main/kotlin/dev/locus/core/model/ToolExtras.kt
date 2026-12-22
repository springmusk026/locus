package dev.locus.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Something a tool's result holds for the user only ([Part.ToolResult.extras]): shown in the chat's step
 * row, never in a provider request. Today these are pictures an MCP server returned that the chat's model
 * can't see, pictures Locus didn't show (docs/design/mcp-connectors.md, "Pictures in replies"), and the files
 * and links a server returned ("Files and links in replies").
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

    /**
     * A file an MCP server returned (an embedded resource or a sound), saved in the workspace
     * (docs/design/mcp-connectors.md, "Files and links in replies"). [path] is the file; [storedPath] is relative to
     * the whole workspace (the documents provider's id); [mimeType] and [type] come from its bytes, never the server.
     * [claimed] is the name the server gave when Locus changed its extension to match the bytes.
     */
    @Serializable
    @SerialName("file")
    data class File(
        val name: String,
        val mimeType: String,
        val path: String,
        val storedPath: String,
        val size: Long,
        val type: String,
        val claimed: String? = null,
    ) : ToolExtra

    /** A file the server returned that Locus didn't save, and why. */
    @Serializable
    @SerialName("file_not_saved")
    data class FileNotSaved(val reason: FileRefusal) : ToolExtra

    /**
     * A `resource_link` the server returned: shown, never fetched. [url] is as sent (only http and https are ever
     * tappable); [label], [host], [mimeType] and [size] are what the server said, hidden characters taken out.
     */
    @Serializable
    @SerialName("link")
    data class Link(val url: String, val label: String, val host: String? = null, val mimeType: String? = null, val size: Long? = null) : ToolExtra

    /** Links past the most shown in one result ([count] of them). */
    @Serializable
    @SerialName("links_not_shown")
    data class LinksNotShown(val count: Int) : ToolExtra
}

/** Why a file a tool returned wasn't saved. */
@Serializable
enum class FileRefusal {
    /** Over the size limit (checked before decoding). */
    TOO_LARGE,

    /** Not valid base64, or no content. */
    BROKEN,

    /** More files in one result than Locus saves. */
    TOO_MANY,

    /** The room for connector files is full. */
    NO_ROOM,

    /** Writing it failed (a link at its name, a full disk, no chat). */
    WRITE_FAILED,

    /** A Read-only or scheduled run, which writes nothing to the workspace. */
    READ_ONLY,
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
