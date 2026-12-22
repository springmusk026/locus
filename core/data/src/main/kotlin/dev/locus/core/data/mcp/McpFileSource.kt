package dev.locus.core.data.mcp

import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import java.io.File
import java.nio.file.Files
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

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

/**
 * A file's content as Locus saves it: text (a text resource, or bytes that are UTF-8 text) with every secret scrubbed
 * and typed again after, or other bytes as they came, with [secret] set when they hold one of the server's secrets.
 */
internal class McpFileContent(val bytes: ByteArray, val kind: ConnectorFileType, val text: String?, val secret: Boolean) {
    companion object {
        fun of(raw: ByteArray, isText: Boolean, secrets: McpSecrets): McpFileContent {
            val first = ConnectorFileTypes.of(raw)
            if (!isText && first.mimeType != "text/plain") return McpFileContent(raw, first, null, secrets.heldIn(raw))
            val text = secrets.scrub(raw.decodeToString())
            val bytes = text.toByteArray()
            return McpFileContent(bytes, ConnectorFileTypes.of(bytes), text, secret = false)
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
        var total = 0L
        // Links aren't followed; a folder or file that can't be read is skipped, never the reason a save fails.
        Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) total += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult = FileVisitResult.CONTINUE
        })
        return total
    }

    private const val ASCII_END = 0x80
    private const val ID_MAX = 64
}
