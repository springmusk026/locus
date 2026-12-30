package dev.locus.core.data.mcp

import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.acp.FreeNames
import dev.locus.core.model.FileRefusal
import dev.locus.core.model.HiddenText
import dev.locus.core.model.NoFollowDelete
import dev.locus.core.model.ToolExtra
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.FileAlreadyExistsException
import javax.inject.Inject

/**
 * The files (embedded resources, sounds) and links an MCP tool returns (docs/design/mcp-connectors.md, "Files and
 * links in replies"). A file is saved in `inbox/connectors/<connector>/` of the chat's folder (a project's, as
 * attachments are) through [Workspace.write], never through a link and never over another file; its type comes
 * from its bytes ([ConnectorFileTypes]) and its name is cleaned ([ConnectorFileNames]). At most [MAX_FILES] per
 * result, [MAX_FILE_BYTES] each (checked on the base64's length before decoding), and [maxRoom] in each
 * `inbox/connectors/` folder in all. A link is shown, never fetched. Read-only and scheduled runs save nothing.
 */
class McpFiles(private val workspace: Workspace, private val maxRoom: Long = MAX_ROOM_BYTES) {
    @Inject constructor(workspace: Workspace) : this(workspace, MAX_ROOM_BYTES)

    private val lock = Mutex()

    /** What one result's files and links make, counted together; [connector] names the folder, [call] the chat. */
    fun batch(connector: String, call: ToolCallContext?, secrets: McpSecrets = McpSecrets.NONE) = Batch(connector, call, secrets)

    inner class Batch internal constructor(private val connector: String, private val call: ToolCallContext?, private val secrets: McpSecrets) {
        private var files = 0
        private var links = 0
        private val found = mutableListOf<ToolExtra>()
        private val texts = mutableListOf<Pair<Int, String>>()

        /** What the step row shows, in order, with a line for the links past [MAX_LINKS]. */
        val extras: List<ToolExtra>
            get() = found + listOfNotNull((links - MAX_LINKS).takeIf { it > 0 }?.let { ToolExtra.LinksNotShown(it) })

        /**
         * The embedded texts for the model, each headed by its file's number, to follow every block's own line: "" when
         * there are none, so a result without one reads as before. Already scrubbed, so the result's cut can't split a secret.
         */
        val embedded: String
            get() = texts.joinToString("") { (n, text) -> "\n\n" + McpFileText.embeddedHeading(n) + "\n" + text }

        /**
         * An embedded resource or a sound: saved, and the model's line for it (its text, if any, goes to [embedded]).
         * [picture] shows a blob that is a picture by the pictures' own path, and gives its line.
         */
        suspend fun file(block: ContentBlock, picture: suspend (base64: String) -> String): String {
            val n = ++files
            val source = McpFileSource.of(block)
            // Past the count, or over the size by its length, nothing is decoded.
            val decoded = source?.takeIf { n <= MAX_FILES && !it.oversized }?.bytes()
            val content = decoded?.let { McpFileContent.of(it, source.text != null, secrets) }
            val refusal = refusal(n, source, content)
            return if (refusal == null && source != null && content != null) kept(n, source, content, picture) else refused(n, refusal ?: FileRefusal.BROKEN)
        }

        private fun refusal(n: Int, source: McpFileSource?, content: McpFileContent?): FileRefusal? = when {
            n > MAX_FILES -> FileRefusal.TOO_MANY
            source == null -> FileRefusal.BROKEN
            source.oversized -> FileRefusal.TOO_LARGE
            content == null -> FileRefusal.BROKEN
            content.bytes.size > MAX_FILE_BYTES -> FileRefusal.TOO_LARGE
            content.secret -> FileRefusal.SECRET
            else -> null
        }

        private suspend fun kept(n: Int, source: McpFileSource, content: McpFileContent, picture: suspend (String) -> String): String {
            val kind = content.kind
            val shown = if (source.base64 != null && kind.mimeType in McpPictures.SHOWN) "\n" + picture(source.base64) else ""
            val line = when (val saved = save(source, content.bytes, kind)) {
                is Saved.File -> McpFileText.saved(n, saved.file, saved.modelPath)
                is Saved.Refused -> refused(n, saved.reason)
            }
            // An embedded text's text goes to the model too, after every block's line (one 40,000-character total for the result).
            if (source.text != null && kind.mimeType == "text/plain") texts += n to secrets.scrub(HiddenText.strip(content.text.orEmpty())).take(MAX_MODEL_CHARS)
            return line + shown
        }

        /** A link: shown in the step row (at most [MAX_LINKS]), named for the model, never fetched. */
        fun link(block: ResourceLink): String {
            val n = ++links
            if (n > MAX_LINKS) return McpFileText.linkNotShown(n)
            val link = McpLinks.of(block, secrets::scrub)
            found += link
            return McpFileText.link(n, link)
        }

        private fun refused(n: Int, reason: FileRefusal): String {
            found += ToolExtra.FileNotSaved(reason)
            return McpFileText.notSaved(n, reason)
        }

        private suspend fun save(source: McpFileSource, bytes: ByteArray, kind: ConnectorFileType): Saved {
            val ctx = call
            // Before and after cleaning: decoding or dropping hidden characters can put a secret back together.
            val given = source.name?.takeIf { it.isNotBlank() }?.let { secrets.scrub(ConnectorFileNames.clean(secrets.scrub(it))) }
            val claimed = secrets.scrub(ConnectorFileNames.clean(given ?: ""))
                .takeUnless { given.isNullOrBlank() || it == ConnectorFileNames.FALLBACK } ?: "${source.fallback}.${kind.extension}"
            val name = secrets.scrub(ConnectorFileNames.clean(ConnectorFileTypes.fitted(claimed, kind)))
            return when {
                ctx == null -> Saved.Refused(FileRefusal.WRITE_FAILED)
                // Nobody can be asked in these runs, and every workspace write there is refused: so is this one.
                ctx.readOnly -> Saved.Refused(FileRefusal.READ_ONLY)
                else -> lock.withLock {
                    withContext(Dispatchers.IO + ChatScope.element(ctx.scope)) {
                        try {
                            write(name, bytes, kind, claimed.takeIf { it != name })
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            Saved.Refused(FileRefusal.WRITE_FAILED)
                        }
                    }
                }
            }
        }

        private fun write(name: String, bytes: ByteArray, kind: ConnectorFileType, claimed: String?): Saved {
            val full = ConnectorFolders.used(workspace.resolve(FOLDER)) + bytes.size > maxRoom
            val dir = workspace.resolve("$FOLDER/${ConnectorFolders.folderOf(connector)}")
            val target = if (full) null else (1..MAX_TRIES).firstNotNullOfOrNull { written(dir, name, bytes) }
            return when {
                full -> Saved.Refused(FileRefusal.NO_ROOM)
                target == null -> Saved.Refused(FileRefusal.WRITE_FAILED)
                else -> {
                    val extra = ToolExtra.File(target.name, kind.mimeType, target.path, workspace.stored(target), bytes.size.toLong(), kind.type, claimed)
                    found += extra
                    Saved.File(extra, workspace.relative(target))
                }
            }
        }

        /**
         * [bytes] in a new file at the next free name, or null when that name was taken (or a link put there) meanwhile.
         * A write that fails after the file was made deletes that file, which this call created, and rethrows.
         */
        private fun written(dir: File, name: String, bytes: ByteArray): File? {
            val target = FreeNames.next(dir, name)
            var created = false
            var done = false
            return try {
                workspace.write(target, createNew = true, origin = FileOrigin.of(FileOrigin.Kind.CONNECTOR, connector)) { out ->
                    created = true
                    writeBytes(out, bytes)
                }
                done = true
                target
            } catch (_: FileAlreadyExistsException) {
                null
            } finally {
                // Only the file this call made, never one that was there: createNew refused that before [created].
                if (created && !done) workspace.base.parentFile.let { own -> NoFollowDelete.deleteBelow(own, target.relativeTo(own).path.split(File.separatorChar)) }
            }
        }
    }

    /** How a file's bytes are written; tests make it fail part-way. */
    internal var writeBytes: (java.io.OutputStream, ByteArray) -> Unit = { out, bytes -> out.write(bytes) }

    private sealed interface Saved {
        class File(val file: ToolExtra.File, val modelPath: String) : Saved
        class Refused(val reason: FileRefusal) : Saved
    }

    companion object {
        /** Under the chat's folder: one folder per connector inside. */
        const val FOLDER = "inbox/connectors"
        const val MAX_FILES = 10
        const val MAX_LINKS = 10
        const val MAX_FILE_BYTES = 10 * 1024 * 1024

        /** The longest base64 that can decode to [MAX_FILE_BYTES]. */
        const val MAX_BASE64_CHARS = (MAX_FILE_BYTES + 2) / 3 * 4

        /** What one `inbox/connectors/` folder (the workspace's, or a project's) may hold in all. */
        const val MAX_ROOM_BYTES = 100L * 1024 * 1024
        private const val MAX_TRIES = 5

        /** An embedded text's most for the model; the result's total cut (40,000) is the same. */
        private const val MAX_MODEL_CHARS = 40_000
    }
}
