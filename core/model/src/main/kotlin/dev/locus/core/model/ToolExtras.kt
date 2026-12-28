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

    /** Not text, and its bytes hold one of the server's own secrets (its environment's values), which can't be scrubbed out. */
    SECRET,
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

    /** The provider's reply named an address for the picture instead of holding it; Locus never opens it. */
    ADDRESS_ONLY,

    /** Locus couldn't keep a copy: the write failed, or there was no chat. */
    STORAGE_FULL,

    /** The chat's space for pictures is full. */
    CHAT_FULL,
}

/** Pictures in a model's own reply (docs/design/reply-pictures.md). */
object ReplyPictures {
    /**
     * What the model reads later where its reply had a picture. Always these words, whatever became of the picture and
     * however many there were, so earlier turns stay the same bytes for the prompt cache.
     */
    const val NOTE = "[You returned a picture here. Locus doesn't send pictures from replies back to you.]"

    /** What a run "answered" when its reply was pictures alone, where only words go: a scheduled task's result, the Telegram bot. */
    const val ONLY = "The reply is a picture. Open the chat to see it."

    /** The same when none of them could be shown. */
    const val ONLY_NOT_SHOWN = "The reply was a picture, but Locus couldn't show it. Open the chat to see why."

    /** What stands for a reply of [pictures] and no words; null without any. */
    fun inWords(pictures: List<ToolExtra>): String? = if (pictures.isEmpty()) null else if (anyShown(pictures)) ONLY else ONLY_NOT_SHOWN

    /** Whether Locus kept any of a reply's [pictures], so there is one to look at. */
    fun anyShown(pictures: List<ToolExtra>): Boolean = pictures.any { it is ToolExtra.Picture }

    /** At most this many are kept from one reply. More than a tool result's: each was asked for and paid for. */
    const val MAX = 10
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
