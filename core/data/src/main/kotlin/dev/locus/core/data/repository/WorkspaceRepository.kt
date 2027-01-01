package dev.locus.core.data.repository

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.R
import dev.locus.core.data.acp.AttachRefusal
import dev.locus.core.data.backup.isNoSpace
import dev.locus.core.linux.EngineStateException
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.LinuxHealth
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.FileTrees
import dev.locus.core.model.Part
import androidx.core.graphics.scale
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.data.images.SampleRounding
import dev.locus.core.data.images.decodeSampled
import dev.locus.core.data.images.sampleSize
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class WorkspaceEntry(val path: String, val name: String, val isDirectory: Boolean, val size: Long, val modified: Long)

/** File operations the user performs from the Workspace screen (the agent uses its own tools). */
@Singleton
class WorkspaceRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val workspace: Workspace,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) {
    /** Attachments read without following a link (#597). */
    private val files = AttachmentFiles(workspace)

    suspend fun list(path: String): List<WorkspaceEntry> = withContext(io) {
        // A connected folder (docs/design/connected-folders.md): listed through its provider.
        val c = workspace.connected
        c?.target(path)?.let { t ->
            if (!c.existing(t).isDirectory) throw EngineStateException(EngineText.Res(R.string.data_workspace_is_file, t.path), "${t.path} is a file.")
            return@withContext c.list(t, fresh = true)
                .map { WorkspaceEntry(t.child(it.name).path, it.name, it.isDirectory, if (it.isDirectory) 0 else it.size, it.modified) }
                .sortedWith(compareByDescending<WorkspaceEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
        }
        workspace.resolve(path).listFiles().orEmpty()
            .map { it.toEntry() }
            .sortedWith(compareByDescending<WorkspaceEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    /**
     * The files the composer's `@` list searches: the project's folder for a project chat ([scope]), else
     * the whole workspace, named as the agent's file tools name them (docs/design/saved-prompts.md).
     */
    suspend fun mentionFiles(scope: ChatScopeSpec?): dev.locus.core.agent.tools.FileMentions.Listing =
        withContext(io + ChatScope.element(scope)) { dev.locus.core.agent.tools.FileMentions.list(workspace) }

    /** Text preview, or null for binary files. */
    /** The most recently changed files, for home. Skips hidden folders and dependency trees. */
    suspend fun recent(limit: Int): List<WorkspaceEntry> = withContext(io) {
        val skip = setOf("node_modules", "venv", ".venv", "__pycache__", "build", "dist", "target")
        workspace.resolve(".").walkTopDown()
            .maxDepth(4)
            // Never into a linked folder: Linux can link to anywhere on the phone, Locus's own data included.
            .onEnter { dir -> dir == workspace.resolve(".") || (!dir.name.startsWith(".") && dir.name !in skip && !FileTrees.isLink(dir)) }
            .filter { !FileTrees.isLink(it) }
            .filter { it.isFile && !it.name.startsWith(".") }
            .let { files -> newest(files, limit) { it.lastModified() } }
            .map { it.toEntry() }
    }

    suspend fun preview(path: String, maxChars: Int = 200_000): String? = withContext(io) {
        val file = workspace.resolve(path)
        val bytes = file.inputStream().use { input ->
            val buffer = ByteArray(minOf(file.length(), maxChars.toLong()).toInt())
            var read = 0
            while (read < buffer.size) {
                val n = input.read(buffer, read, buffer.size - read)
                if (n < 0) break
                read += n
            }
            buffer.copyOf(read)
        }
        if (bytes.any { it == 0.toByte() }) null else bytes.decodeToString()
    }

    suspend fun import(uri: Uri, intoFolder: String): String = withContext(io) {
        val name = displayName(uri) ?: "imported-${System.currentTimeMillis()}"
        val target = uniqueFile(workspace.resolve(intoFolder), name)
        // Never through a link a Linux program left at the name or on the way (Workspace.write).
        context.contentResolver.openInputStream(uri)?.use { input -> workspace.write(target) { input.copyTo(it) } }
            ?: throw EngineStateException(EngineText.Res(R.string.data_workspace_read_failed), "Could not read the selected file.")
        // The user's own file, whatever was at this path before.
        workspace.origins.replaced(workspace.originKey(target), origin = null)
        workspace.relative(target)
    }

    /**
     * Copies a file another app shared into [intoFolder], under the [SharedImport] rules: `content://`
     * from another app only, at most [SharedImport.MAX_BYTES]. Throws [SharedImportException] with
     * the reason otherwise; a partial copy is removed.
     */
    suspend fun importShared(uri: Uri, intoFolder: String): String = withContext(io) {
        SharedImport.refusal(uri.scheme, uri.authority, context.packageName)?.let { throw SharedImportException(it) }
        val name = displayName(uri) ?: "shared-${System.currentTimeMillis()}"
        val target = try {
            val input = context.contentResolver.openInputStream(uri) ?: throw SharedImportException(SharedImport.UNREADABLE)
            input.use { source ->
                createNew(workspace.resolve(intoFolder), name) { out ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        copied += n
                        SharedImport.checkSize(copied)
                        out.write(buffer, 0, n)
                    }
                }.first
            }
        } catch (e: Exception) {
            // createNew removed what it had copied; nothing else is touched.
            if (e is SharedImportException || e is kotlinx.coroutines.CancellationException) throw e
            throw SharedImportException(e.message ?: SharedImport.UNREADABLE)
        }
        workspace.relative(target)
    }

    /**
     * Copies an attachment into `inbox/` of the folder the chat's tools are rooted at: the project's
     * folder in a project chat ([scope]; docs/design/projects.md), otherwise the whole workspace. Its
     * [Part.Attachment.workspacePath] is relative to that same folder, so the path the model is told
     * is the one read_file, ls and Linux's `/workspace` resolve. Photos are downscaled to at most
     * 1568 px on the long edge (larger images cost more and gain nothing for vision models) and saved
     * as JPEG.
     *
     * With a [limit] (a coding agent's chat, where the inbox is the agent's to read), a credential's name is refused
     * before anything is read, a file the provider says is larger than the phone's free space before it's opened, and the
     * copy stops there whatever the provider said: [AttachmentRefusedException], with nothing left in the inbox. A photo is
     * still downscaled, so its copy is small whatever the original's size. A file picked from Locus's own workspace that
     * [ImportLimit.inPlace] takes as it is isn't copied.
     *
     * Cancelled, nothing of it stays in the inbox, also while the read hangs ([CancellableCopy]).
     */
    suspend fun importAttachment(uri: Uri, scope: ChatScopeSpec? = null, limit: ImportLimit? = null): Part.Attachment =
        droppedIfCancelled(io) { copy -> withContext(io) { attachmentFrom(uri, scope, limit, copy) } }

    /** Deletes the copy an attachment was imported into: it was cancelled before the user had it. Never a file taken [ImportLimit.inPlace]. */
    suspend fun discardImported(a: Part.Attachment) = withContext(kotlinx.coroutines.NonCancellable + io) {
        File(a.path).takeIf { isImported(it) }?.let { FileTrees.delete(it) }
    }

    private suspend fun attachmentFrom(uri: Uri, scope: ChatScopeSpec?, limit: ImportLimit?, copy: CancellableCopy): Part.Attachment {
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        limit?.let { refuseByName(uri, it) }
        if (mime.startsWith("image/") && mime != "image/gif") {
            val bitmap = decodePhoto(uri)
            if (bitmap != null) {
                val scale = minOf(1f, PHOTO_EDGE.toFloat() / maxOf(bitmap.width, bitmap.height))
                val scaled = if (scale < 1f) bitmap.scale((bitmap.width * scale).toInt(), (bitmap.height * scale).toInt()) else bitmap
                val name = (displayName(uri) ?: "photo").substringBeforeLast('.') + ".jpg"
                return saveAttachment(name, "image/jpeg", scope, copy) { scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
            }
        }
        val name = displayName(uri) ?: "imported-${System.currentTimeMillis()}"
        val own = limit?.let { ownFile(uri, it) }
        return when {
            own != null -> attachment(own, mime)
            limit != null -> importLimited(uri, name, mime, scope, limit, copy)
            else -> importWhole(uri, name, mime, scope, copy)
        }
    }

    /** The workspace's own file behind [uri], picked through Locus's documents provider, when [limit] takes it as it is. */
    private fun ownFile(uri: Uri, limit: ImportLimit): File? =
        uri.takeIf { it.authority == "${context.packageName}.workspace" }
            ?.let { runCatching { workspace.resolveStored(android.provider.DocumentsContract.getDocumentId(it)) }.getOrNull() }
            ?.takeIf { it.isFile && limit.inPlace(it) }

    private suspend fun importWhole(uri: Uri, name: String, mime: String, scope: ChatScopeSpec?, copy: CancellableCopy): Part.Attachment {
        val input = context.contentResolver.openInputStream(uri) ?: throw EngineStateException(EngineText.Res(R.string.data_workspace_read_failed), "Could not read the selected file.")
        val finalMime = if (name.endsWith(".jpg") && mime.startsWith("image/")) "image/jpeg" else mime
        return input.use { source -> saveAttachment(name, finalMime, scope, copy) { source.copyTo(it) } }
    }

    /**
     * Copies the stream [open] gives into the inbox as [name], within [limit]: its name and [declaredSize] checked
     * before [open] is called, then the copy stopped where the phone hasn't room for it and what it needs later ([CopyRoom]).
     * A partial copy is removed, then or when the read fails.
     */
    internal suspend fun importStream(
        name: String,
        mime: String,
        declaredSize: Long?,
        scope: ChatScopeSpec? = null,
        limit: ImportLimit,
        copy: CancellableCopy? = null,
        open: () -> java.io.InputStream,
    ): Part.Attachment = withContext(io) {
        if (limit.refuseName(name)) throw AttachmentRefusedException(name, AttachRefusal.SECRET)
        val room = CopyRoom.of(limit.freeBytes(workspace.base))
        val fits = { size: Long -> limit.needs(size) <= room }
        if (declaredSize != null && !fits(declaredSize)) throw AttachmentRefusedException(name, AttachRefusal.NO_SPACE)
        withContext(ChatScope.element(scope)) {
            // A read that fails half-way: createNew removes the part copied, so the name stays free.
            val (target, copied) = try {
                open().use { source -> createNew(workspace.resolve(INBOX), name, copy) { out -> copyCapped(source, out, fits) } }
            } catch (e: java.io.IOException) {
                throw if (e.isNoSpace()) AttachmentRefusedException(name, AttachRefusal.NO_SPACE) else e
            }
            if (copied == null) {
                // More than the provider said, or it didn't say: what was copied goes.
                FileTrees.delete(target)
                throw AttachmentRefusedException(name, AttachRefusal.NO_SPACE)
            }
            attachment(target, mime)
        }
    }

    /** A credential's name is refused before a byte of it is read, the photo path included. */
    private fun refuseByName(uri: Uri, limit: ImportLimit) {
        val name = displayName(uri) ?: return
        if (limit.refuseName(name)) throw AttachmentRefusedException(name, AttachRefusal.SECRET)
    }

    private suspend fun importLimited(uri: Uri, name: String, mime: String, scope: ChatScopeSpec?, limit: ImportLimit, copy: CancellableCopy) =
        importStream(name, mime, declaredSize(uri), scope, limit, copy) {
            context.contentResolver.openInputStream(uri) ?: throw EngineStateException(EngineText.Res(R.string.data_workspace_read_failed), "Could not read the selected file.")
        }

    /** What the provider says [uri]'s size is, or null when it doesn't know. */
    private fun declaredSize(uri: Uri): Long? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }

    /**
     * The picture at [uri], decoded already subsampled toward [PHOTO_EDGE] ([photoSampleSize]): its size is
     * read first, so a huge one (a pasted 50 MP photo) never has to fit in memory at full size. One whose size
     * can't be read is decoded whole, as it was before the size check. Null when it can't be decoded.
     */
    private fun decodePhoto(uri: Uri): android.graphics.Bitmap? = decodeSampled(PHOTO_EDGE, SampleRounding.KEEP_DETAIL, fallbackSample = 1) { options ->
        context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
    }

    /**
     * Writes a new attachment named [name] into `inbox/` of [scope]'s root (see [importAttachment]),
     * under a free name, never through a link (Workspace.write). When [write] throws, the partial file
     * is removed; [copy] drops it when the import is cancelled.
     */
    internal suspend fun saveAttachment(name: String, mime: String, scope: ChatScopeSpec?, copy: CancellableCopy? = null, write: (java.io.OutputStream) -> Unit): Part.Attachment =
        withContext(io + ChatScope.element(scope)) {
            val (target, _) = createNew(workspace.resolve(INBOX), name, copy, write)
            attachment(target, mime)
        }

    /**
     * [a], not yet sent, made to fit a chat whose scope is now [scope] (it was just moved into or out of
     * a project): a file already inside the new root only gets its path renamed relative to it; one
     * outside (in the workspace's `inbox/` when the chat moved into a project) is copied into the
     * project's `inbox/`, since the project's tools can't reach it. A file that's gone is left as it was.
     * The copy is read without following a link (#597): with a folder on the way swapped for one, nothing
     * is copied and the [dev.locus.core.agent.ToolException] says why.
     */
    suspend fun attachmentFor(a: Part.Attachment, scope: ChatScopeSpec?): Part.Attachment = withContext(io + ChatScope.element(scope)) {
        val file = File(a.path)
        if (!file.isFile || FileTrees.isLink(file)) return@withContext a
        val real = file.canonicalFile
        val root = workspace.root
        val inside = real.path.startsWith(root.path + File.separator) &&
            runCatching { workspace.resolve(workspace.relative(real)) == real }.getOrDefault(false)
        if (inside) a.copy(path = real.path, workspacePath = workspace.relative(real))
        else files.open(file).use { input -> saveAttachment(real.name, a.mimeType, scope) { out -> input.copyTo(out) } }
    }

    private fun attachment(file: File, mime: String) =
        Part.Attachment(file.name, mime, file.path, workspace.relative(file), file.length(), audio = recordingInfo(file, mime))

    /** Copies the workspace file at [path] into the document [uri] the picker created; a refusal removes that document. */
    suspend fun export(path: String, uri: Uri) = withContext(io) {
        if (!saveOut(workspace.resolve(path), { context.contentResolver.openOutputStream(uri) }) { discardPicked(uri) }) {
            throw EngineStateException(EngineText.Res(R.string.data_workspace_write_failed), "Could not write to the chosen location.")
        }
    }

    /**
     * Copies [file], a workspace file, into the stream [sink] opens (a document another app holds), for
     * export and save_file. [file] is opened first, without following a link Linux put at its name or a
     * folder it swapped for one (#597; [Workspace.open]), so a refusal leaves the destination untouched;
     * it throws a [dev.locus.core.agent.ToolException]. False when [sink] opens nothing.
     */
    internal fun copyOut(file: File, sink: () -> java.io.OutputStream?): Boolean =
        workspace.open(file).use { input -> sink()?.use { out -> input.copyTo(out) } != null }

    /**
     * [copyOut] into a document the system's picker just created: a refusal, or a copy that fails, removes the
     * document by [discard] and throws a [dev.locus.core.agent.ToolException] saying why ([fillPicked]).
     */
    internal fun saveOut(file: File, sink: () -> java.io.OutputStream?, discard: () -> Unit): Boolean =
        fillPicked(file, discard) { copyOut(file, sink) }

    /** Removes the document [uri] the system's picker created (empty, or partly written). */
    fun discardPicked(uri: Uri) {
        runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
    }

    suspend fun delete(path: String) = withContext(io) {
        val c = workspace.connected
        c?.target(path)?.let { return@withContext c.trash(it, TrashEntry.Reason.DELETED) }
        workspace.trash(workspace.entry(path), TrashEntry.Reason.DELETED)
    }

    /** Whether [path] is in a connected folder rather than the workspace. */
    fun isConnected(path: String): Boolean = workspace.connected?.claims(path) == true

    /** A step the user can't take here: [text] for the screen, [english] for logs. */
    private fun fail(text: EngineText, english: String): Nothing = throw EngineStateException(text, english)

    /**
     * A copy of the connected folder's file [path] for the viewers, in the cache (they read files), and
     * the provider's own address for Open with… and Share. Files over [MAX_VIEW_BYTES] aren't copied.
     */
    suspend fun viewConnected(path: String): Pair<File, String?> = withContext(io) {
        val c = workspace.connected ?: error("No connected folders.")
        val t = c.target(path) ?: error("$path isn't in a connected folder.")
        val e = c.existing(t)
        if (e.isDirectory) fail(EngineText.Res(R.string.data_workspace_is_folder, t.path), "${t.path} is a folder.")
        if (e.size > MAX_VIEW_BYTES) {
            val mb = (MAX_VIEW_BYTES / 1024 / 1024).toInt()
            fail(EngineText.Res(R.string.data_workspace_too_big, t.name, mb), "${t.name} is over $mb MB; open it in another app from your Files app.")
        }
        val dir = File(context.cacheDir, "connected-view").apply { deleteRecursively(); mkdirs() }
        val copy = File(dir, t.name)
        c.open(t).use { input -> copy.outputStream().use { input.copyTo(it) } }
        if (e.modified > 0) copy.setLastModified(e.modified)
        copy to c.uriOf(t)
    }

    private companion object {
        const val MAX_VIEW_BYTES = 50L * 1024 * 1024

        /** Names [createNew] tries when each one it picks is taken before it can create it. */
        const val MAX_NAME_TRIES = 100

        /** Attached photos are saved as JPEG at this quality. */
        const val JPEG_QUALITY = 85
    }

    suspend fun trash(): List<TrashEntry> = withContext(io) { workspace.trashEntries() }

    suspend fun restore(id: String): String = withContext(io) { workspace.restore(id) }

    /** Deletes everything in the trash for good; returns how many went ([Workspace.emptyTrash]). */
    suspend fun emptyTrash(): Int = withContext(io) { workspace.emptyTrash() }

    suspend fun purge(id: String) = withContext(io) { workspace.purgeTrash(id) }

    /** A link is listed by its own path, so an action on it is on the link; opening it still leads to its target. */
    private fun File.pathInWorkspace(): String {
        if (!FileTrees.isLink(this)) return workspace.relative(this)
        val folder = workspace.relative(absoluteFile.parentFile)
        return if (folder == ".") name else "$folder/$name"
    }

    private fun File.toEntry() = WorkspaceEntry(pathInWorkspace(), name, isDirectory, if (isFile) length() else 0, lastModified())

    private fun displayName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }?.replace('/', '_')

    /**
     * Writes a new file into [dir] with [block], named [name] or the next free "name (n)", never through a link
     * (Workspace.write). It's created exclusively (`O_EXCL`): a name something else takes between the choice and the
     * create is skipped for the next one, so [block] only ever writes into a file this call made. When [block]
     * throws, that file is removed; nothing else is. With [copy] it's that one's to remove.
     */
    private fun <T> createNew(dir: File, name: String, copy: CancellableCopy? = null, block: (java.io.OutputStream) -> T): Pair<File, T> {
        var attempts = 0
        while (true) {
            val target = uniqueFile(dir, name)
            var created = false
            try {
                val result = workspace.write(target, createNew = true) { out ->
                    created = true
                    block(copy?.into(target, out) ?: out)
                }
                return target to result
            } catch (e: Exception) {
                if (created) copy?.drop() ?: FileTrees.delete(target)
                if (created || e !is java.nio.file.FileAlreadyExistsException || ++attempts >= MAX_NAME_TRIES) throw e
            }
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        dir.mkdirs()
        var candidate = File(dir, name)
        var n = 1
        // FileTrees.exists: a dangling link Linux left at a name counts as taken, never written through.
        while (FileTrees.exists(candidate)) {
            candidate = File(dir, "${name.substringBeforeLast('.', name)} ($n)${name.substringAfterLast('.', "").let { if (it.isEmpty() || !name.contains('.')) "" else ".$it" }}")
            n++
        }
        return candidate
    }
}

/** An attached photo's long edge at most, in pixels ([WorkspaceRepository.importAttachment]). */
internal const val PHOTO_EDGE = 1568

/**
 * The largest power-of-two subsampling that still leaves a [width] × [height] picture at least [PHOTO_EDGE]
 * on its long edge, so the decode is small and the final downscale keeps full quality; 1 for a small
 * picture or an unknown size.
 */
internal fun photoSampleSize(width: Int, height: Int): Int = sampleSize(width, height, PHOTO_EDGE, SampleRounding.KEEP_DETAIL)

/** Where attachments go, inside the chat's root. */
private const val INBOX = "inbox"

/** Whether [file] is where Locus puts its copies of attachments, which it clears up; anything else is the user's own file. */
internal fun isImported(file: File): Boolean = file.parentFile?.name == INBOX

/**
 * What a coding agent's chat lets in ([WorkspaceRepository.importAttachment]): what the phone has room for ([freeBytes]), no
 * name [refuseName] refuses. A file of the workspace that is [inPlace] already isn't copied. [needs]: the bytes a file of this
 * size takes from here on, this copy and those made to send it, so that one let in also goes.
 */
class ImportLimit(
    val freeBytes: (File) -> Long = File::getUsableSpace,
    val inPlace: (File) -> Boolean = { false },
    val needs: (size: Long) -> Long = { it },
    val refuseName: (String) -> Boolean,
)

/** How much of the phone's free space the copies of an attached file may take. */
internal object CopyRoom {
    /** Left free: below this much the phone counts as full, and Linux can't install anything ([LinuxHealth]). */
    const val RESERVE = LinuxHealth.STORAGE_PROBLEM_BYTES

    /** On a phone that is as full as that already, still a small file, such as a screenshot or a log. */
    const val SMALL = 25L * 1024 * 1024

    /** Of [free] bytes. Never more than half of them when little is left. */
    fun of(free: Long): Long = maxOf(free - RESERVE, minOf(free / 2, SMALL))
}

/** A file kept out of the inbox, and [why]: a credential's name, or no room on the phone for the copy. */
class AttachmentRefusedException(val name: String, val why: AttachRefusal) : java.io.IOException("$name was refused: $why")

/** Copies [source] to [out] as long as what was read [fits]; the count, or null when there was more. */
internal fun copyCapped(source: java.io.InputStream, out: java.io.OutputStream, fits: (Long) -> Boolean): Long? {
    val buf = ByteArray(COPY_BUFFER)
    var total = 0L
    while (true) {
        val n = source.read(buf)
        if (n < 0) return total
        total += n
        if (!fits(total)) return null
        out.write(buf, 0, n)
    }
}

private const val COPY_BUFFER = 64 * 1024
