package dev.locus.core.agent.tools

import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.ToolException
import dev.locus.core.model.FileTrees
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.ProjectPolicy
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class TrashEntry(
    val id: String,
    /** Path relative to the whole workspace (not a project's folder). */
    val originalPath: String,
    val reason: Reason,
    val trashedAt: Long,
    val isDirectory: Boolean,
    /**
     * The connected folder ([dev.locus.core.model.ConnectedFolder.id]) [originalPath] is in, or null for
     * the workspace. Its [originalPath] is then the agent's `folders/<name>/…` path.
     */
    val folderId: String? = null,
) {
    enum class Reason { DELETED, OVERWRITTEN, MOVED_OVER, MOVED_AWAY }
}

/**
 * An undo of [path], a change made in the connected folder [folder] (its name), which isn't connected now. [taken]:
 * that name is another connected folder's now, or the folder's own since it was connected afresh.
 */
class FolderNotConnectedException(path: String, val folder: String, val taken: Boolean) :
    ToolException("'$path' was in a folder that isn't connected under that name now.")

/**
 * The agent's folder. Every path the model supplies is resolved inside [root]; anything that
 * escapes it (via `..` or symlinks) is rejected. Destructive changes are made recoverable: deleted
 * files and the previous contents of overwritten files go to [trashDir] and can be restored.
 *
 * In a project chat ([ChatScope]), [root] is the project's folder, so paths resolve, and are shown,
 * relative to it, and nothing outside it can be named (docs/design/projects.md). Trash entries and
 * change records always use paths relative to the whole workspace ([stored]), so the Workspace
 * screen and Undo, which run outside any chat, find them.
 */
class Workspace(
    base: File,
    private val trashDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The folders the user connected through Android's picker; null where there are none (tests, the documents provider). */
    connectedFolders: ConnectedFolderSource? = null,
) {
    private val canonicalBase: File = base.apply { mkdirs() }.canonicalFile

    /**
     * The file layer for connected folders (`folders/<name>/…`; docs/design/connected-folders.md), or
     * null without any source. The file tools ask it first; [resolve] refuses its paths, so no other
     * tool (Linux above all) can be pointed at one by accident.
     */
    val connected: ConnectedFiles? = connectedFolders?.let { ConnectedFiles(it, this, clock) }

    /** The whole workspace, whatever chat is running. */
    val base: File get() = canonicalBase

    /**
     * Which files hold content from outside (docs/design/taint.md, "Files from outside"). Kept beside the trash, in
     * Locus's own storage. What moves files here ([trash], [restore] and so on) keeps it right; a tool that writes one
     * says so with [write]'s `origin`, or after a whole rewrite with [FileOrigins.replaced].
     */
    val origins: FileOrigins by lazy {
        FileOrigins.at(File(trashDir.path + ".origins.json"), canonicalBase).also { o -> connected?.let { o.overlap = it::overlap } }
    }

    /** What [origins] knows [file] by; a link by its own path. */
    fun originKey(file: File): String = storedEntry(file)

    /** The folder paths resolve in: the project's in a project chat, otherwise the whole workspace. */
    val root: File get() = scopedRoot()

    private fun scopedRoot(): File {
        val folder = ChatScope.current()?.folder ?: return canonicalBase
        // A folder that fails the check can't come from Locus's own project editor; refuse rather than widen.
        val clean = ProjectPolicy.cleanFolder(folder) ?: throw ToolException("This project's folder '$folder' isn't a valid workspace folder.")
        val dir = File(canonicalBase, clean).apply { mkdirs() }.canonicalFile
        if (!dir.path.startsWith(canonicalBase.path + File.separator)) throw ToolException("This project's folder is outside the workspace.")
        return dir
    }

    fun resolve(path: String): File = resolveIn(scopedRoot(), path, if (ChatScope.current() != null) "the project's folder" else "the workspace")

    /** Resolves [path] against the whole workspace, ignoring any project (trash and undo records). */
    fun resolveStored(path: String): File = resolveIn(canonicalBase, path, "the workspace")

    private fun resolveIn(root: File, path: String, what: String): File {
        val cleaned = path.trim().removePrefix("/").ifEmpty { "." }
        val file = File(root, cleaned).canonicalFile
        if (file != root && !file.path.startsWith(root.path + File.separator)) {
            throw ToolException("Path '$path' is outside $what.")
        }
        // A connected folder isn't a file on disk: only the file tools reach it, through [connected].
        connected?.let { c ->
            val rel = file.relativeTo(root).path.replace(File.separatorChar, '/')
            if (c.claims(rel) || c.claims(cleaned)) throw ToolException(c.notReachable(path))
        }
        // Canonicalising resolves every link it can, so a link still on the path is a dangling one,
        // which a write would follow to create its target anywhere on the phone (Linux can plant
        // `notes.md -> /data/data/dev.locus/files/agent-home/...`; docs/design/linux-isolation.md).
        var at: File? = file
        while (at != null && at != root) {
            if (FileTrees.isLink(at)) throw ToolException("'$path' goes through a link to something that doesn't exist; Locus won't follow it.")
            at = at.parentFile
        }
        return file
    }

    /**
     * Why [path] isn't the plain path it looks like, or null when it is: walking it from the root
     * component by component, no part that exists is a symbolic link, and the real (canonical) file is
     * exactly the named one, outside `.git` and `.locus`. Remembered folder approvals match paths by
     * name, while every tool acts on the canonical file, so they only apply where the two agree.
     */
    fun indirection(path: String): String? {
        // A connected folder has no links, and its paths are only ever matched by name.
        if (connected?.claims(path) == true) return null
        val root = scopedRoot()
        val parts = path.trim().removePrefix("/").split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return "'$path' climbs out with '..'."
        var current = root
        for (part in parts) {
            current = File(current, part)
            if (java.nio.file.Files.isSymbolicLink(current.toPath())) return "'${current.relativeTo(root).path}' is a symbolic link."
            if (!current.exists()) break
        }
        val named = parts.fold(root) { dir, part -> File(dir, part) }
        val real = named.canonicalFile
        if (real.path != named.path) return "'$path' resolves to somewhere else."
        val segments = real.relativeTo(canonicalBase).path.split(File.separatorChar)
        if (segments.any { it == ".git" || it == ".locus" }) return "'$path' is inside a protected folder."
        return null
    }

    /** [file]'s path as the agent sees it: relative to the project's folder in a project chat. */
    fun relative(file: File): String = file.canonicalFile.relativeTo(scopedRoot()).path.ifEmpty { "." }

    /** [file]'s path relative to the whole workspace, for records read outside the chat (trash, undo). */
    fun stored(file: File): String = file.canonicalFile.relativeTo(canonicalBase).path.ifEmpty { "." }

    /**
     * Writes [text] to [file] (from [resolve]) for the file tools, never through a link: every folder
     * from the workspace down is checked, missing ones are created, the file is opened with
     * `O_NOFOLLOW`, and on Android the opened descriptor must really be [file] before anything is
     * written ([NoFollowFiles]; docs/design/linux-isolation.md, "Closing the write race").
     */
    fun writeText(file: File, text: String) {
        try {
            NoFollowFiles.write(canonicalBase, file, text.toByteArray())
        } catch (e: NoFollowFiles.LinkException) {
            throw ToolException("${e.message} A program in Linux may have put it there.")
        }
    }

    /**
     * Streams content into [file] (from [resolve]) with the same checks as [writeText]: downloads,
     * imports, screenshots, synced and copied files. A partly written file is left when [block] throws. With
     * [createNew], [file] must be a new file ([java.nio.file.FileAlreadyExistsException] otherwise, before [block] runs).
     * [origin]: where the content comes from, when that is outside; it is remembered before any of it is written.
     */
    inline fun <T> write(file: File, createNew: Boolean = false, origin: FileOrigin? = null, block: (java.io.OutputStream) -> T): T =
        try {
            if (origin != null && !createNew) origins.mark(originKey(file), origin)
            NoFollowFiles.writeStream(base, file, createNew = createNew) { out ->
                if (createNew) startNew(file, origin)
                block(out)
            }
        } catch (e: NoFollowFiles.LinkException) {
            throw ToolException("${e.message} A program in Linux may have put it there.")
        }

    /** Remembers [origin] for the empty [file] this call just made: only what is written now, whatever was at its path before. It goes again when that can't be saved. */
    @PublishedApi
    internal fun startNew(file: File, origin: FileOrigin?) {
        val key = originKey(file)
        runCatching { origins.replaced(key, origin) }.onFailure {
            FileTrees.delete(file)
            origins.forget(key)
        }.getOrThrow()
    }

    fun existing(path: String): File = resolve(path).also { if (!it.exists()) throw ToolException("'$path' does not exist.") }

    /**
     * What [path] names for a delete or a move: the link itself when its last part is one (its target stays where it
     * is; a link to something that is gone can be removed too), otherwise [existing].
     */
    fun entry(path: String): File {
        val cleaned = path.trim().trim('/')
        val name = cleaned.substringAfterLast('/')
        if (name !in setOf("", ".", "..") && connected?.claims(cleaned) != true) {
            val named = File(resolve(cleaned.substringBeforeLast('/', "")), name)
            if (FileTrees.isLink(named)) return named
        }
        return existing(path)
    }

    /** Whether [file], as it is named, lies inside the workspace (and not in the trash). */
    internal fun contains(file: File): Boolean =
        file.absoluteFile.toPath().normalize().let { it != canonicalBase.toPath() && it.startsWith(canonicalBase.toPath()) }

    /** Makes folder [dir] and its parents: checked for links inside the workspace, plainly outside it (the trash). */
    internal fun makeFolder(dir: File) {
        if (!contains(dir)) {
            dir.mkdirs()
            return
        }
        try {
            NoFollowFiles.makeFolder(canonicalBase, dir)
        } catch (e: NoFollowFiles.LinkException) {
            throw ToolException("${e.message} A program in Linux may have put it there.")
        }
    }

    /** [stored], for an [entry]: a link is named by its own path, not by where it leads. */
    private fun storedEntry(file: File): String =
        if (FileTrees.isLink(file)) File(file.absoluteFile.parentFile.canonicalFile, file.name).relativeTo(canonicalBase).path else stored(file)

    /** How an entry's `entry.json` is written; a seam so tests can simulate a full disk. */
    internal var metaWriter: (File, String) -> Unit = TrashStore::writeMeta

    /** How [trash] moves a file into its entry; a seam so tests can make the move fail. */
    internal var mover: (File, File) -> Unit = { from, to -> TrashStore.move(from, to) }

    /** How a move renames; a seam so tests can make it need a copy. */
    internal var renamer: (File, File) -> Boolean = File::renameTo

    /**
     * Moves [file] into the trash and returns its entry. The entry (`entry.json`, written atomically) is
     * written first and the file moved after, so an interruption never leaves a file that is gone from the
     * workspace without an entry (#742). If either step fails the entry folder is removed, [file] stays where
     * it was, and the error is rethrown. A link ([entry]) is moved as a link.
     */
    fun trash(file: File, reason: TrashEntry.Reason): TrashEntry {
        val entryDir = newEntryDir()
        val id = entryDir.name
        val entry = TrashEntry(id, storedEntry(file), reason, clock(), !FileTrees.isLink(file) && file.isDirectory)
        writeEntry(entryDir, entry)
        try {
            origins.copied(entry.originalPath, FileOrigins.kept(id))
            mover(file, File(entryDir, PAYLOAD))
        } catch (e: Exception) {
            FileTrees.delete(entryDir)
            origins.forget(FileOrigins.kept(id))
            throw e
        }
        origins.forget(entry.originalPath)
        return entry
    }

    /** Names a new trash entry; a seam so tests can make two names equal. */
    internal var newId: () -> String = { TrashStore.newId(clock()) }

    /**
     * Makes the folder of a new trash entry. Two items trashed in the same millisecond can draw the same name, so a
     * name that is taken is left alone and another is drawn: an entry never lands in, or on, an earlier one.
     */
    private fun newEntryDir(): File {
        trashDir.mkdirs()
        while (true) {
            val dir = File(trashDir, newId())
            if (dir.mkdir()) return dir
            if (!FileTrees.exists(dir)) throw java.io.IOException("Couldn't make a folder in the workspace trash.")
        }
    }

    /** Writes [entry] as [entryDir]'s `entry.json`; if that fails the whole entry folder goes and the error is rethrown. */
    private fun writeEntry(entryDir: File, entry: TrashEntry) {
        try {
            metaWriter(entryDir, TrashStore.encode(entry))
        } catch (e: Exception) {
            FileTrees.delete(entryDir)
            throw e
        }
    }

    /**
     * Keeps a copy of [file]'s current contents before it is overwritten. A single file in the workspace
     * is read without following a link swapped in on the way (#542; [dev.locus.core.model.NoFollowFiles]):
     * a coding agent overwriting `src/x` while it swaps `src` for a link to Locus's data would otherwise
     * get that private file copied into the trash, where Restore puts it back in the workspace.
     */
    fun backup(file: File, reason: TrashEntry.Reason): TrashEntry {
        val entryDir = newEntryDir()
        val id = entryDir.name
        val entry = TrashEntry(id, stored(file), reason, clock(), file.isDirectory)
        val payload = File(entryDir, PAYLOAD)
        runCatching {
            origins.copied(entry.originalPath, FileOrigins.kept(id))
            copyForBackup(file, payload)
        }.onFailure { FileTrees.delete(entryDir); origins.forget(FileOrigins.kept(id)) }.getOrThrow()
        writeEntry(entryDir, entry)
        return entry
    }

    private fun copyForBackup(file: File, payload: File) {
        if (file.isFile && file.absoluteFile.toPath().normalize().startsWith(canonicalBase.toPath())) {
            read(file, "copy") { input -> payload.outputStream().use { input.copyTo(it) } }
            // Keep the mode, as FileTrees.copy did before: Undo and Restore put a script back with its executable bit.
            // Only the mode is read here, never the content; a failure only loses the mode.
            runCatching {
                java.nio.file.Files.setPosixFilePermissions(payload.toPath(), java.nio.file.Files.getPosixFilePermissions(file.toPath()))
            }
        } else {
            FileTrees.copy(file, payload, overwrite = true)
        }
    }

    /**
     * Reads [file], a file in the workspace (from [resolve], or found below a folder it gave), with
     * [block], never through a link Linux planted or swapped in on the way (#592; [NoFollowFiles.readStream];
     * docs/design/linux-isolation.md, "Closing the read race"). Links that stay inside are resolved
     * first; one leading out, or a folder swapped for a link after this, is refused with a [ToolException].
     * Every read the file tools show the model goes through here: `read_file`, `view_image`, the edit
     * tools' originals and previews, search, outline, `project_info` and the repository's instructions.
     */
    fun <T> read(file: File, block: (java.io.InputStream) -> T): T = read(file, "read", block)

    private fun <T> read(file: File, verb: String, block: (java.io.InputStream) -> T): T =
        checkedRead(file, verb) { real -> NoFollowFiles.readStream(canonicalBase, real, block = block) }

    /**
     * [file] opened as [read] opens it, for a caller that hands the stream on (an `sftp_upload` source);
     * closing it closes the file.
     */
    fun open(file: File): java.io.InputStream = checkedRead(file, "read") { real -> NoFollowFiles.openRead(canonicalBase, real) }

    private fun <T> checkedRead(file: File, verb: String, open: (File) -> T): T {
        val real = file.canonicalFile.takeIf { it.path.startsWith(canonicalBase.path + File.separator) }
            ?: throw ToolException("'${file.name}' leads outside the workspace; Locus won't $verb it.")
        return try {
            open(real)
        } catch (e: NoFollowFiles.LinkException) {
            throw ToolException("${e.message} A program in Linux may have put it there.")
        }
    }

    /** At most [max] bytes from the start of [file], read as [read] does. */
    fun readBytes(file: File, max: Int = Int.MAX_VALUE): ByteArray = read(file) { input -> if (max == Int.MAX_VALUE) input.readBytes() else with(CodeFiles) { input.readHead(max) } }

    /** [file]'s text (UTF-8), read as [read] does. */
    fun readText(file: File): String = read(file) { it.reader().readText() }

    /** [file]'s lines, read as [read] does. */
    fun readLines(file: File): List<String> = read(file) { it.bufferedReader().readLines() }

    /**
     * The trash, newest first. A folder with a kept `payload` but no readable `entry.json` (an interrupted
     * delete, or an older version) is still listed, with an entry rebuilt from its id, to be restored to
     * `recovered/<id>` ([TrashStore.read]). Folders with neither, and leftover `*.tmp` files, are skipped.
     */
    fun trashEntries(): List<TrashEntry> =
        trashDir.listFiles().orEmpty()
            .filter { it.isDirectory }
            .mapNotNull { TrashStore.read(it) }
            .sortedByDescending { it.trashedAt }

    /**
     * Keeps a copy of something outside the workspace (a connected folder's file or folder, at the
     * agent's [originalPath]) in the trash: [fill] writes it to the file it's given.
     */
    fun keep(originalPath: String, folderId: String, reason: TrashEntry.Reason, isDirectory: Boolean, fill: (File) -> Unit): TrashEntry {
        val entryDir = newEntryDir()
        val id = entryDir.name
        try {
            origins.copied(ConnectedFiles.originKey(folderId, originalPath), FileOrigins.kept(id))
            fill(File(entryDir, PAYLOAD))
        } catch (e: Exception) {
            FileTrees.delete(entryDir)
            origins.forget(FileOrigins.kept(id))
            throw e
        }
        val entry = TrashEntry(id, originalPath, reason, clock(), isDirectory, folderId)
        writeEntry(entryDir, entry)
        return entry
    }

    /**
     * What is at [path] now, a path as change records and trash entries store it: relative to the whole
     * workspace, or a connected folder's `folders/<name>/…`. For change tracking and undo.
     */
    fun storedItem(path: String): StoredItem {
        connected?.storedTarget(path)?.let { return connected.item(it) }
        return FileItem(this, resolveStored(path))
    }

    /**
     * [storedItem] for undoing a change whose earlier version is [before] (its trash entry's id or snapshot reference;
     * null: the change created the path). Throws when what's there can't be known: the storage didn't answer, or
     * ([FolderNotConnectedException]) the record is of a connected folder that isn't connected (under that name) now. "Couldn't look" is never "nothing there".
     */
    fun itemToUndo(path: String, before: String?): StoredItem {
        val item = storedItem(path)
        val folder = connected?.storedTarget(path)?.folder?.id
        val entry = before?.takeIf(SAFE_ID::matches)?.let { TrashStore.read(File(trashDir, it)) }
        val moved = when {
            entry != null -> entry.folderId != folder
            // A command's snapshot is of the workspace.
            before != null -> false
            // Nothing says where a created path was: without such a folder in the workspace, it was in a connected one.
            else -> folder == null && connected != null && !item.exists && ConnectedFiles.topOf(path)?.let { !File(canonicalBase, it).isDirectory } == true
        }
        if (moved) {
            // The workspace's own folder of that name, hidden by a connected one: nothing to connect again.
            if (entry != null && entry.folderId == null) throw ToolException("'$path' was in the workspace, where a connected folder has its place now.")
            throw FolderNotConnectedException(path, ConnectedFiles.topOf(path).orEmpty().substringAfter('/'), taken = folder != null)
        }
        item.requireSeen()
        return item
    }

    /**
     * Whether [path], as change records store it, now goes through a link in the workspace. Records name real files,
     * so a link on the way was put there since, and what it leads to isn't the file the record is about.
     */
    fun leadsElsewhere(path: String): Boolean =
        connected?.storedTarget(path) == null && stored(resolveStored(path)) != path.trim().removePrefix("/")

    /**
     * Puts a trashed item back. If something now occupies its path, that is trashed first. An entry rebuilt
     * from a kept payload ([trashEntries]) goes back to `recovered/<id>`; [allowRecovered] false (undo, which
     * must put the file back where it was) refuses one instead.
     */
    fun restore(id: String, allowRecovered: Boolean = true): String {
        val entryDir = File(trashDir, id)
        val entry = restorable(entryDir, allowRecovered)
        if (entry.folderId != null) {
            val c = connected ?: throw ToolException("${entry.originalPath} was in a connected folder, which isn't available here.")
            c.restore(entry, File(entryDir, PAYLOAD))
            purgeTrash(id)
            return entry.originalPath
        }
        val payload = File(entryDir, PAYLOAD)
        replacing(entry.originalPath) { target ->
            origins.copied(FileOrigins.kept(id), originKey(target))
            target.parentFile?.mkdirs()
            if (!payload.renameTo(target)) FileTrees.copy(payload, target, overwrite = true)
        }
        purgeTrash(id)
        return entry.originalPath
    }

    /**
     * Runs [place], which puts something at [storedPath]. What is there now goes to the trash first; if [place]
     * fails it comes back from there, so a restore that fails leaves the path as it was. If that fails too, it stays
     * in the trash and this throws [RestoreIncompleteException].
     */
    private fun replacing(storedPath: String, place: (File) -> Unit) {
        val target = named(storedPath)
        val displaced = if (FileTrees.exists(target)) trash(target, TrashEntry.Reason.MOVED_OVER) else null
        try {
            place(target)
        } catch (e: Exception) {
            throw if (runCatching { cameBack(storedPath, target, displaced) }.getOrDefault(false)) e else RestoreIncompleteException(storedPath, displaced != null, e)
        }
    }

    /** Clears what a failed [replacing] left at [target] and brings [displaced] back; false when it couldn't. */
    private fun cameBack(storedPath: String, target: File, displaced: TrashEntry?): Boolean {
        // Only while the path still leads where it did: never through a link put there meanwhile.
        if (runCatching { named(storedPath) }.getOrNull() != target) return displaced == null
        FileTrees.delete(target)
        if (displaced == null) origins.forget(originKey(target)) else takeBack(displaced.id, target)
        return FileTrees.exists(target) == (displaced != null)
    }

    /** The entry at [storedPath] itself: a link that is there now is what [restore] replaces, never what it leads to. */
    private fun named(storedPath: String): File {
        val cleaned = storedPath.trim('/')
        // Refused with the reason, as any other path in a connected folder is.
        if (connected?.claims(cleaned) == true) return resolveStored(storedPath)
        return File(resolveStored(cleaned.substringBeforeLast('/', "")), cleaned.substringAfterLast('/'))
    }

    /** Puts [displaced], which made way for something at [file], there again; throws, and leaves it in the trash, when something is there. */
    internal fun bringBack(file: File, displaced: TrashEntry) {
        if (FileTrees.exists(file)) throw java.nio.file.FileAlreadyExistsException(file.name)
        takeBack(displaced.id, file)
    }

    /** Moves the item in trash entry [id] to [target], where nothing is, and removes the entry. */
    private fun takeBack(id: String, target: File) {
        origins.copied(FileOrigins.kept(id), originKey(target))
        TrashStore.move(File(File(trashDir, id), PAYLOAD), target)
        purgeTrash(id)
    }

    private fun restorable(entryDir: File, allowRecovered: Boolean): TrashEntry {
        val entry = TrashStore.read(entryDir) ?: throw ToolException("Trash entry ${entryDir.name} isn't there any more.")
        if (!allowRecovered && TrashStore.isRecovered(entryDir)) {
            throw ToolException("The earlier version's details were lost, so it can't go back in place. It's in the Trash as recovered/${entryDir.name}.")
        }
        return entry
    }

    /**
     * Puts [payload] (a command snapshot's blob; docs/design/shell-snapshots.md) back at [originalPath], a path
     * relative to the whole workspace, with permission bits [mode]. Whatever is there now goes to the trash
     * first, as [restore] does. The payload is copied, never moved: other snapshots share it. Written without
     * following a link ([NoFollowFiles]). Nothing says what the earlier version held, so the path's origin stays.
     */
    fun restoreCopy(originalPath: String, payload: File, mode: Int) {
        val origin = origins.of(originKey(named(originalPath)))
        replacing(originalPath) { target ->
            origin?.let { origins.mark(originKey(target), it) }
            write(target) { out -> java.nio.file.Files.newInputStream(payload.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS).use { it.copyTo(out) } }
            ShellSnapshots.setMode(target.toPath(), mode)
        }
    }

    /**
     * The kept copy of trash entry [id] (a file, or a folder for a trashed folder), or null once it has
     * been restored or purged. Read it, never move it: [restore] does that.
     */
    fun trashPayload(id: String): File? {
        if (!SAFE_ID.matches(id)) return null
        return File(File(trashDir, id), PAYLOAD).takeIf { it.exists() }
    }

    fun purgeTrash(id: String) {
        // A trashed folder can hold links Linux made; deleting must never follow them.
        File(trashDir, id).let(FileTrees::delete)
        origins.forget(FileOrigins.kept(id))
    }

    /** Where trashed items are kept, for measuring it (Settings → … → Storage). Read it, never write into it. */
    val trashFolder: File get() = trashDir

    /**
     * Deletes every trash entry (the user confirmed Empty trash), never following a link inside one.
     * Undo for changes whose earlier version was here then says it's gone. Returns how many were removed.
     */
    fun emptyTrash(): Int =
        trashDir.listFiles().orEmpty().count { entry -> FileTrees.delete(entry) }.also { origins.forget(FileOrigins.KEPT) }

    private companion object {
        const val PAYLOAD = TrashStore.PAYLOAD
        val SAFE_ID = Regex("[0-9a-f-]{1,40}")
    }
}
