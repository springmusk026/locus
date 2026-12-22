package dev.locus.core.data.mcp

import dev.locus.core.agent.tools.SendFile
import dev.locus.core.model.FileRefusal
import dev.locus.core.model.HiddenText
import dev.locus.core.model.ToolExtra
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import java.net.URI

/** A `resource_link` as Locus keeps and shows it: every string with hidden characters taken out, nothing fetched. */
object McpLinks {
    /** Only these are ever tappable; every other scheme (file:, data:, javascript:, intent:, content:, custom) is text. */
    val TAPPABLE = setOf("http", "https")

    fun of(block: ResourceLink): ToolExtra.Link {
        val url = shown(block.uri, MAX_URL)
        val label = shown(block.title?.takeIf { it.isNotBlank() } ?: block.name, MAX_LABEL).ifEmpty { url.take(MAX_LABEL) }
        return ToolExtra.Link(url, label, hostOf(url), block.mimeType?.let { shown(it, MAX_TYPE) }?.ifEmpty { null }, block.size?.toLong()?.takeIf { it >= 0 })
    }

    /** [url]'s host when it's a web address Locus would let the user open; null for anything else. */
    fun hostOf(url: String): String? = runCatching { URI(url) }.getOrNull()
        ?.takeIf { it.scheme?.lowercase() in TAPPABLE }?.host?.lowercase()?.takeIf { it.isNotEmpty() }

    /** [text] on one line, without hidden or control characters, at most [max] characters. */
    fun shown(text: String, max: Int): String =
        HiddenText.strip(text).filterNot { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }.trim().take(max)

    private const val MAX_URL = 2_000
    private const val MAX_LABEL = 200
    private const val MAX_TYPE = 100
}

/** The words the model reads for the files and links an MCP result held (inside the server's marked block). */
internal object McpFileText {
    fun saved(n: Int, file: ToolExtra.File, path: String): String =
        "[File $n: ${file.name} (${file.type}, ${SendFile.readableSize(file.size)}), saved to $path" +
            (file.claimed?.let { ". The server named it “$it”; Locus named it by its contents" } ?: "") + "]"

    fun notSaved(n: Int, reason: FileRefusal): String = "[File $n: not saved, ${why(reason)}.]"

    fun why(reason: FileRefusal): String = when (reason) {
        FileRefusal.TOO_LARGE -> "larger than 10 MB"
        FileRefusal.BROKEN -> "it can't be read"
        FileRefusal.TOO_MANY -> "more than ${McpFiles.MAX_FILES} files in one result"
        FileRefusal.NO_ROOM -> "the folder for connector files is full (${McpFiles.MAX_ROOM_BYTES / BYTES_PER_MB} MB)"
        FileRefusal.WRITE_FAILED -> "it couldn't be written"
        FileRefusal.READ_ONLY -> "this run can't write to the workspace"
    }

    fun link(n: Int, link: ToolExtra.Link): String = "[Link $n: “${link.label}”, ${link.url} (not fetched)]"

    fun linkNotShown(n: Int): String = "[Link $n: not shown, more than ${McpFiles.MAX_LINKS} links in one result.]"

    private const val BYTES_PER_MB = 1024 * 1024
}
