package dev.locus.core.data.mcp

import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** A file block's bytes as the server sent them: base64 or text, its uri (for the name), and the name to use without one. */
internal class McpFileSource(val name: String?, val base64: String?, val text: String?, val fallback: String) {
    /** Over [McpFiles.MAX_FILE_BYTES] by its length alone, before anything is decoded. */
    val oversized: Boolean get() = (base64?.length ?: 0) > McpFiles.MAX_BASE64_CHARS || (text?.length ?: 0) > McpFiles.MAX_FILE_BYTES

    /** The bytes: the base64 decoded (null when it isn't base64), or the text as UTF-8. */
    fun bytes(): ByteArray? = if (base64 != null) McpPictures.base64(base64) else text?.toByteArray()

    companion object {
        fun of(block: ContentBlock): McpFileSource? = when (block) {
            is AudioContent -> McpFileSource(null, block.data, null, "audio")
            is EmbeddedResource -> when (val r = block.resource) {
                is BlobResourceContents -> McpFileSource(r.uri, r.blob, null, "file")
                is TextResourceContents -> McpFileSource(r.uri, null, r.text, "file")
                else -> null
            }
            else -> null
        }
    }
}

/** The `inbox/connectors/` folders: a connector's folder name, and how much they hold. */
internal object ConnectorFolders {
    /** A connector's id as a folder name: ASCII letters, digits, `-` and `_` only. */
    fun folderOf(connector: String): String =
        connector.filter { (it.isLetterOrDigit() && it.code < ASCII_END) || it == '-' || it == '_' }.take(ID_MAX).ifEmpty { "connector" }

    /** The bytes of the regular files under [dir], links not followed. */
    fun used(dir: File): Long {
        if (!dir.isDirectory) return 0
        return Files.walk(dir.toPath()).use { paths ->
            paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.mapToLong { runCatching { Files.size(it) }.getOrDefault(0) }.sum()
        }
    }

    private const val ASCII_END = 0x80
    private const val ID_MAX = 64
}
