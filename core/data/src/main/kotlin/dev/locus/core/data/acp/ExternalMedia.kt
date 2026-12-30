package dev.locus.core.data.acp

import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.acp.AcpConnection.Companion.long
import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import dev.locus.core.model.BoundedRead
import dev.locus.core.model.FileTrees
import dev.locus.core.model.NoFollowDelete
import dev.locus.core.model.NoFollowFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.util.Base64

/**
 * A file or picture the agent handed over (docs/design/external-agents.md, "Files and pictures from the
 * agent"): an `image`, `audio` or embedded `resource` content block, kept as a file Locus saved
 * ([stored]: [path] is relative to the workspace), or a `resource_link` naming a file on the agent's
 * machine ([path] absolute, as the agent wrote it). The transcript keeps only the path; the bytes that
 * came inline ([data], [text]) are written out before it's stored ([ExternalMediaSink]) and never kept in it.
 */
@Serializable
data class ExternalFile(
    val name: String,
    val mimeType: String,
    val path: String,
    val stored: Boolean,
    val size: Long = 0,
    /** Base64 bytes from an image, audio or blob resource block, until they are saved. */
    @Transient val data: String? = null,
    /** An embedded text resource's text, until it is saved. */
    @Transient val text: String? = null,
) {
    val image: Boolean get() = mimeType.startsWith("image/")

    /** Still carries bytes that must be written out before the transcript keeps it. */
    val inline: Boolean get() = data != null || text != null

    companion object {
        /**
         * A content block that is a file: an `image`, `audio`, a `resource` (blob, or text with a uri) or a
         * `resource_link` to a local file (`file://…` or an absolute path). Null for text, for a link to a
         * web address ([webLink] reads that), and for anything unreadable.
         */
        fun of(element: JsonElement?): ExternalFile? {
            val o = element.obj()
            return when (o?.get("type").str()) {
                "image", "audio" -> o?.let(::media)
                "resource" -> o?.get("resource").obj()?.let(::resource)
                "resource_link" -> o?.let(::link)
                else -> null
            }
        }

        /** ImageContent / AudioContent: the bytes inline, named after the uri when there is one. */
        private fun media(o: JsonObject): ExternalFile? = o["data"].str()?.takeIf { it.isNotEmpty() }?.let { data ->
            val kind = o["type"].str() ?: "image"
            val mime = o["mimeType"].str() ?: if (kind == "image") "image/png" else "audio/wav"
            ExternalFile(nameFor(o["uri"].str(), mime, kind), mime, path = "", stored = false, data = data)
        }

        /** EmbeddedResource's resource: a blob or a text, with its uri. */
        private fun resource(r: JsonObject): ExternalFile? = r["uri"].str()?.let { uri ->
            val mime = r["mimeType"].str() ?: guessMime(uri)
            val name = nameFor(uri, mime, "file")
            val blob = r["blob"].str()
            val text = r["text"].str()
            when {
                blob != null -> ExternalFile(name, mime, path = "", stored = false, data = blob)
                text != null -> ExternalFile(name, mime, path = "", stored = false, text = text)
                else -> null
            }
        }

        /** ResourceLink to a local file; one to a web address is [webLink]'s. */
        private fun link(o: JsonObject): ExternalFile? = o["uri"].str()?.let(LocalFileRefs::localPath)?.let { path ->
            val name = o["name"].str()?.takeIf { it.isNotBlank() && '/' !in it } ?: path.substringAfterLast('/')
            ExternalFile(name, o["mimeType"].str() ?: guessMime(path), path, stored = false, size = o["size"].long() ?: 0)
        }

        /** A `resource_link` to a web address, as a Markdown link for the reply's text. */
        fun webLink(element: JsonElement?): String? {
            val o = element.obj()?.takeIf { it["type"].str() == "resource_link" }
            val uri = o?.get("uri").str()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            if (o == null || uri == null) return null
            val label = (o["title"].str() ?: o["name"].str() ?: uri).replace("]", "")
            return "[$label]($uri)"
        }

        private fun nameFor(uri: String?, mime: String, fallback: String): String {
            val fromUri = uri?.let { LocalFileRefs.localPath(it) ?: it }?.substringAfterLast('/')?.substringBefore('?')
                ?.takeIf { it.isNotBlank() && it.length <= MAX_NAME && it != "." && it != ".." }
            return fromUri ?: "$fallback.${extensionFor(mime)}"
        }

        private fun extensionFor(mime: String): String {
            val type = mime.substringBefore(';').lowercase()
            return EXTENSIONS[type] ?: if (type.startsWith("text/")) "txt" else "bin"
        }

        /** The MIME type by the name's extension, for a link the agent sent without one. */
        fun guessMime(path: String): String = MIME_TYPES[path.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

        private val EXTENSIONS = mapOf(
            "image/png" to "png", "image/jpeg" to "jpg", "image/jpg" to "jpg", "image/gif" to "gif", "image/webp" to "webp",
            "image/svg+xml" to "svg", "audio/wav" to "wav", "audio/x-wav" to "wav", "audio/mpeg" to "mp3", "audio/ogg" to "ogg",
            "text/markdown" to "md", "application/json" to "json", "application/pdf" to "pdf",
        )

        private val MIME_TYPES = mapOf(
            "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif", "webp" to "image/webp",
            "svg" to "image/svg+xml", "pdf" to "application/pdf", "md" to "text/markdown", "json" to "application/json",
            "html" to "text/html", "htm" to "text/html", "mp3" to "audio/mpeg", "wav" to "audio/wav", "mp4" to "video/mp4",
            "zip" to "application/zip",
        ) + listOf("txt", "log", "kt", "java", "py", "js", "ts", "sh", "c", "h", "rs", "go", "toml", "yaml", "yml", "xml", "css").associateWith { "text/plain" }

        private const val MAX_NAME = 120
    }
}

/** Writes the bytes an agent sent inline to a file, returning the [ExternalFile] that names it ([ExternalFile.stored]). */
fun interface ExternalMediaSink {
    fun save(chatId: String, file: ExternalFile): ExternalFile
}

/**
 * [this] with the bytes of every file or picture in it saved by [media] for chat [chatId] first (the transcript keeps
 * the path); with no sink (tests), or one that can't, they show as missing.
 */
internal fun AcpUpdate.savedBy(media: ExternalMediaSink?, chatId: String): AcpUpdate {
    fun save(file: ExternalFile): ExternalFile = if (!file.inline) file else media?.save(chatId, file) ?: file.copy(data = null, text = null)
    fun save(content: AcpToolContent): AcpToolContent = if (content is AcpToolContent.File && content.file.inline) AcpToolContent.File(save(content.file)) else content
    return when (this) {
        is AcpUpdate.AgentFile -> copy(file = save(file))
        is AcpUpdate.ToolCall -> if (call.content.any { it.inline }) copy(call = call.copy(content = call.content.map(::save))) else this
        is AcpUpdate.ToolCallUpdate -> if (patch.content.orEmpty().any { it.inline }) copy(patch = patch.copy(content = patch.content?.map(::save))) else this
        else -> this
    }
}

private val AcpToolContent.inline get() = this is AcpToolContent.File && file.inline

/** What Locus remembers of a file in `inbox/agents/` (docs/design/taint.md, "Files from outside"). */
private val FROM_AGENT = FileOrigin.of(FileOrigin.Kind.AGENT)

/**
 * Saves what agents send into the workspace's `inbox/agents/<chat>/`, where Locus's viewer opens it and
 * other apps get it through the workspace's DocumentsProvider, as with the files Locus's own agent sends.
 * Larger than [maxBytes], or unreadable base64: not saved, and the chat says the file isn't there.
 */
class WorkspaceMediaSink(private val workspace: Workspace, private val maxBytes: Long = MAX_BYTES) : ExternalMediaSink {
    override fun save(chatId: String, file: ExternalFile): ExternalFile {
        val bytes = runCatching {
            file.data?.let { if (it.length / 4L * 3 > maxBytes) null else Base64.getMimeDecoder().decode(it) } ?: file.text?.toByteArray()
        }.getOrNull()
        if (bytes == null || bytes.size > maxBytes) return file.copy(data = null, text = null)
        return runCatching {
            val dir = workspace.resolveStored(chatFolder(chatId))
            val target = unique(dir, safeName(file.name))
            workspace.write(target, origin = FROM_AGENT) { it.write(bytes) }
            file.copy(path = workspace.stored(target), stored = true, size = bytes.size.toLong(), data = null, text = null)
        }.getOrElse { file.copy(data = null, text = null) }
    }

    private fun safeName(name: String) = name.replace(Regex("[/\\\\:*?\"<>|\\x00-\\x1f]"), "_").trim('.', ' ').ifEmpty { "file" }

    private fun unique(dir: File, name: String): File {
        dir.mkdirs()
        return FreeNames.next(dir, name)
    }

    companion object {
        const val FOLDER = "inbox/agents"

        /** Chat [chatId]'s folder in the workspace, where what its agent sends is saved. */
        fun chatFolder(chatId: String): String = "$FOLDER/${chatId.filter { it.isLetterOrDigit() || it == '-' }}"

        /** Where the copies of Linux files chat [chatId] showed are kept ([AgentFileResolver]). */
        fun linuxCopies(chatId: String): String = "${chatFolder(chatId)}/linux"

        /** Most Locus saves of one file an agent sends inline: 25 MB. */
        const val MAX_BYTES = 25L * 1024 * 1024
    }
}

/**
 * Where a path on the phone's Linux really is (docs/design/external-agents.md, "Files and pictures from
 * the agent"): `/workspace` is Locus's workspace, `/tmp` Linux's own temp folder, `~` is `/root`, and the
 * rest is inside the Linux system's folder [rootfs]. Null for anything that would end up outside those:
 * relative paths, `..` steps, and links leading out (the real, canonical path must stay inside).
 */
class LinuxPaths(private val rootfs: File, private val workspace: File, private val tmp: File) {
    fun resolve(path: String): File? {
        val parts = LocalFileRefs.localPath(path)?.split('/')?.filter { it.isNotEmpty() && it != "." }
        if (parts == null || parts.any { it == ".." }) return null
        val (base, rest) = when (parts.firstOrNull()) {
            "workspace" -> workspace to parts.drop(1)
            "tmp" -> tmp to parts.drop(1)
            else -> rootfs to parts
        }
        val named = rest.fold(base) { dir, part -> File(dir, part) }
        return runCatching {
            val root = base.canonicalFile
            val real = named.canonicalFile
            real.takeIf { it == root || it.path.startsWith(root.path + File.separator) }
        }.getOrNull()
    }

    /** Which of the trees [resolve] serves holds [real] (a path it returned): the root a checked read is anchored at. */
    fun rootOf(real: File): File? = listOf(workspace, tmp, rootfs).map { runCatching { it.canonicalFile }.getOrNull() }
        .firstOrNull { it != null && real.path.startsWith(it.path + File.separator) }
}

/**
 * Files an agent's reply names in its Markdown (`![a picture](/root/x.png)`, `[report](file:///workspace/r.pdf)`),
 * taken out of the text so the chat shows them as file cards instead of a picture that can't load or a
 * link that goes nowhere. Code (fenced or inline) is left as it is.
 */
object LocalFileRefs {
    data class Ref(val path: String, val label: String, val image: Boolean)

    data class Extracted(val text: String, val refs: List<Ref>)

    // ![alt](target "title") or [label](target), target optionally in <>.
    private val LINK = Regex("""(!?)\[([^\]\n]*)]\(\s*(<[^>\n]+>|[^)\s]+)(?:\s+"[^"\n]*")?\s*\)""")

    /**
     * [markdown] with its local file links taken out. Text without one comes back exactly as it was; with one,
     * only the lines outside code change: a line a picture was taken from is dropped when nothing else was on it,
     * so no run of blank lines is left, and fenced code keeps every character.
     */
    fun extract(markdown: String): Extracted {
        val refs = mutableListOf<Ref>()
        val lines = ArrayList<String>()
        var fenced = false
        markdown.split('\n').forEach { line ->
            val fence = line.trimStart().startsWith("```") || line.trimStart().startsWith("~~~")
            if (fence) fenced = !fenced
            if (fence || fenced) {
                lines += line
                return@forEach
            }
            val before = refs.size
            val replaced = replaceOutsideCode(line, refs)
            // A line that held only a picture goes, with a blank line next to it, rather than leaving gaps.
            val emptied = refs.size > before && replaced.isBlank()
            // A picture taken out of a line leaves no trailing space behind it.
            if (!emptied) lines += if (refs.size > before) replaced.trimEnd() else replaced else if (lines.lastOrNull()?.isBlank() == true) lines.removeAt(lines.lastIndex)
        }
        if (refs.isEmpty()) return Extracted(markdown, emptyList())
        val text = lines.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }.joinToString("\n")
        return Extracted(text, refs.distinctBy { it.path })
    }

    private fun replaceOutsideCode(line: String, refs: MutableList<Ref>): String {
        // Inline code spans stay as they are: split on backticks, touch the even pieces only.
        val pieces = line.split('`')
        return pieces.mapIndexed { i, piece ->
            if (i % 2 == 1) {
                piece
            } else {
                LINK.replace(piece) { m ->
                    val target = m.groupValues[3].removePrefix("<").removeSuffix(">")
                    val path = localPath(target) ?: return@replace m.value
                    val image = m.groupValues[1] == "!"
                    val label = m.groupValues[2].trim()
                    refs += Ref(path, label.ifEmpty { path.substringAfterLast('/') }, image)
                    if (image) "" else label.ifEmpty { path.substringAfterLast('/') }
                }
            }
        }.joinToString("`")
    }

    /**
     * [target] as an absolute path on the agent's machine: `file://` decoded, `~` as `/root`; null for
     * web addresses, relative links, anchors and anything else.
     */
    fun localPath(target: String): String? {
        val t = target.trim()
        val raw = when {
            t.startsWith("file://") -> runCatching { URLDecoder.decode(t.removePrefix("file://").replace("+", "%2B"), "UTF-8") }.getOrNull()?.let {
                // file://host/path: only the local host.
                if (it.startsWith("/")) it else if (it.startsWith("localhost/")) it.removePrefix("localhost") else null
            }
            t == "~" -> "/root"
            t.startsWith("~/") -> "/root/" + t.removePrefix("~/")
            t.startsWith("/") && !t.startsWith("//") -> t
            else -> null
        } ?: return null
        return raw.substringBefore('#').takeIf { it.length > 1 && '\u0000' !in it }
    }
}

/** A file from an agent as the chat can show it. */
sealed interface ExternalFileView {
    val name: String

    /** On the phone: [storedPath] is relative to the workspace (Locus's viewer, sharing); [absolutePath] is the file. */
    data class Ready(override val name: String, val size: Long, val absolutePath: String, val mimeType: String, val storedPath: String) : ExternalFileView

    /** It isn't there (anymore), or Locus couldn't save it. */
    data class Missing(override val name: String, val path: String) : ExternalFileView

    /** On the SSH machine the agent runs on: named, not fetched. */
    data class Remote(override val name: String, val path: String) : ExternalFileView
}

/**
 * Finds the file an agent named or sent: one Locus saved, or a path in the phone's Linux ([LinuxPaths];
 * never outside it). A Linux file outside the workspace is copied into the chat's inbox so Locus's viewer
 * and other apps can open it, at most [maxBytes]; the copy is made again only when the file changed. A key or
 * sign-in file ([SignInFiles]) is never copied: it shows as not found.
 */
class AgentFileResolver(private val workspace: Workspace, private val paths: LinuxPaths, private val maxBytes: Long = WorkspaceMediaSink.MAX_BYTES) {
    fun resolve(chatId: String, file: ExternalFile, onPhone: Boolean): ExternalFileView = resolve(chatId, file.path, file.name, file.mimeType, file.stored, onPhone)

    fun resolve(chatId: String, path: String, name: String, mimeType: String?, stored: Boolean, onPhone: Boolean): ExternalFileView {
        val found = when {
            stored -> path.takeIf { it.isNotEmpty() }?.let { runCatching { workspace.resolveStored(it) }.getOrNull() }?.takeIf { it.isFile }
            !onPhone -> return ExternalFileView.Remote(name, path)
            else -> paths.resolve(path)?.takeIf { it.isFile }?.let { real ->
                inWorkspace(real) ?: if (SignInFiles.matches(path) || SignInFiles.matches(real.path)) null else copied(chatId, path, real)
            }
        }
        return found?.let { ready(it, name, mimeType) } ?: ExternalFileView.Missing(name, path)
    }

    private fun inWorkspace(real: File): File? = real.takeIf { it.path.startsWith(workspace.base.path + File.separator) }

    /** A Linux file outside the workspace, copied into the chat's inbox (again only when it changed); null when too large or the copy fails. */
    private fun copied(chatId: String, path: String, real: File): File? = if (real.length() > maxBytes) {
        null
    } else {
        runCatching {
            val dir = workspace.resolveStored("${WorkspaceMediaSink.linuxCopies(chatId)}/${Integer.toHexString(path.hashCode())}")
            val copy = File(dir, real.name)
            if (!copy.isFile || copy.length() != real.length() || copy.lastModified() < real.lastModified()) {
                dir.mkdirs()
                // Read without following a link swapped in since [paths] checked it (#542), and capped as it's read.
                val root = paths.rootOf(real) ?: throw IOException("$path isn't in Linux")
                runCatching {
                    workspace.write(copy, origin = FROM_AGENT) { out ->
                        NoFollowFiles.readStream(root, real) { input -> if (!BoundedRead.copyAtMost(input, out, maxBytes)) throw IOException("$path grew too large") }
                    }
                }.onFailure { copy.delete() }.getOrThrow()
            }
            copy
        }.getOrNull()
    }

    /**
     * Removes the copies of Linux files made for chat [chatId] ([copied]), when the chat is deleted; what its agent
     * sent and anything else in its folder stay. Linux can write the workspace while this runs, so it's deleted
     * relative to open folders from `files/` down, never through a link, even one swapped in meanwhile
     * ([NoFollowDelete]). True when there are none; false when they couldn't be deleted that way; [sweep] tries again at a later start.
     */
    fun forget(chatId: String): Boolean = delete(WorkspaceMediaSink.linuxCopies(chatId))

    private fun delete(folder: String): Boolean {
        if (!FileTrees.exists(File(workspace.base, folder))) return true
        val parts = folder.split('/')
        val anchor = workspace.base.parentFile
        return parts.none { it.isEmpty() } && anchor != null && NoFollowDelete.deleteBelow(anchor, listOf(workspace.base.name) + parts)
    }

    /**
     * Removes the copies of Linux files of chats that are gone (a delete killed or cancelled after the chat's rows
     * went, a restored backup), but not of one given back to Locus, whose conversation stays: `linux/` in each folder of `inbox/agents/` named by a chat id [exists] says is gone.
     * Nothing else: not a folder with another name, nor anything beside `linux/`. A chat that exists keeps its copies,
     * except of a key or sign-in file ([SignInFiles]). Safe to run again.
     */
    suspend fun sweep(exists: suspend (String) -> Boolean) {
        val folders = File(workspace.base, WorkspaceMediaSink.FOLDER).list().orEmpty().filter { CHAT_ID.matches(it) }
        for (id in folders) if (!exists(id)) forget(id) else forgetSignIns(id)
    }

    /** Each copy has a folder of its own in `linux/`, which goes with it. */
    private fun forgetSignIns(chatId: String) {
        val copies = WorkspaceMediaSink.linuxCopies(chatId)
        File(workspace.base, copies).list().orEmpty().forEach { folder ->
            if (File(workspace.base, "$copies/$folder").list().orEmpty().any(SignInFiles::named)) delete("$copies/$folder")
        }
    }

    private companion object {
        /** Chat ids are UUIDs; a folder named otherwise is never a chat's. */
        val CHAT_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }

    private fun ready(f: File, name: String, mimeType: String?) =
        ExternalFileView.Ready(name, f.length(), f.path, mimeType?.takeIf { it != "application/octet-stream" } ?: ExternalFile.guessMime(f.name), workspace.stored(f))
}
