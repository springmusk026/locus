package dev.locus.core.agent.tools

import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.ToolException
import dev.locus.core.model.ConnectedFolder
import dev.locus.core.model.ConnectedFolders
import dev.locus.core.model.FileTrees
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** One file or folder in a connected folder's document tree, as its provider describes it. */
data class DocEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long = 0,
    val modified: Long = 0,
    /** FLAG_SUPPORTS_WRITE: its contents may be replaced (files). */
    val canWrite: Boolean = true,
    val canDelete: Boolean = true,
    val canRename: Boolean = true,
    /** FLAG_DIR_SUPPORTS_CREATE: files and folders may be made in it (folders). */
    val canCreate: Boolean = true,
)

/** A provider refused or failed: [problem] says how, so the file layer can say what to do. */
open class DocTreeException(val problem: Problem, message: String) : IOException(message) {
    enum class Problem {
        /** The grant is gone: the user revoked it, cleared Locus's data, or the folder moved. */
        PERMISSION_LOST,

        /** The granted folder itself is gone (deleted, or its SD card removed). */
        GONE,

        /** A file or folder inside it isn't there (any more). */
        NOT_FOUND,

        /** The provider doesn't support this (a read-only provider, no rename). */
        UNSUPPORTED,

        /** The provider refused the name or the operation. */
        REJECTED,

        FAILED,
    }
}

/**
 * Something couldn't be put back at [path], and neither could what was there before ([kept]: it is in the trash): the
 * path may be missing or incomplete now. Any other failure of a restore leaves the path as it was.
 */
open class RestoreIncompleteException(
    val path: String,
    val kept: Boolean,
    cause: Throwable,
    message: String = "'$path' couldn't be put back (${cause.message ?: "the write failed"}) and may be missing or incomplete now." +
        if (kept) " What was there is in the workspace trash." else "",
) : ToolException(message) {
    init {
        initCause(cause)
    }
}

/** Deleting [path] failed, and some or all of it may be gone already: the copy in the workspace trash is kept. */
class PartlyDeletedException(path: String, cause: Throwable) : RestoreIncompleteException(
    path,
    kept = true,
    cause,
    "'$path' couldn't be deleted (${cause.message ?: "the storage app failed"}), and some of it may be gone already. A copy of all of it is in the workspace trash.",
)

/** The reading half of a [DocTree]. */
interface DocTreeReader {
    fun root(): DocEntry

    /** The children of the folder at [path], as far as the storage app gives them. */
    fun list(path: List<String>): List<DocEntry>

    /** [list], but throws when the storage app says, or shows, that some are missing from it. */
    fun listAll(path: List<String>): List<DocEntry> = list(path)

    fun open(path: List<String>): InputStream

    /** Drops what is remembered of [path] and everything below it, so that it is asked for again. */
    fun forget(path: List<String>) = Unit
}

/**
 * One connected folder's document tree, by path segments below its top ([] is the top). The Android
 * implementation (core/data's SafDocTree) speaks `DocumentsContract`; tests use a plain folder. It
 * never reaches outside the granted tree: every document is found by listing its parent's children.
 * Throws [DocTreeException].
 */
interface DocTree : DocTreeReader {
    /** Whether the top of [other] is in this tree, or is its top, so that one document has two paths; true too when that can't be told. */
    fun mayHold(other: DocTree): Boolean = false

    /** [mayHold], but null when the storage app didn't say. */
    fun holds(other: DocTree): Boolean? = mayHold(other)

    /** Replaces the contents of the existing file at [path] with everything [content] streams; the caller closes it. */
    fun write(path: List<String>, content: InputStream)

    /** Makes an empty file [name] in [parent] and returns the name the provider gave it (it may add " (1)"). */
    fun createFile(parent: List<String>, name: String): String

    /** Makes a folder [name] in [parent]; returns the name it got. */
    fun createDirectory(parent: List<String>, name: String): String

    /** Deletes the file or folder (with everything in it) at [path]. */
    fun delete(path: List<String>)

    /** Renames [path] within its folder; returns the name it got. */
    fun rename(path: List<String>, newName: String): String

    /** A `content://` address other apps can open [path] by (Open with…, Share), or null where there's none. */
    fun uriOf(path: List<String>): String? = null
}

/** The user's connected folders, from the settings, and a tree for each. */
interface ConnectedFolderSource {
    /** All of them, now (a snapshot; cheap). */
    fun folders(): List<ConnectedFolder>

    fun tree(folder: ConnectedFolder): DocTree
}

/**
 * What is at a stored path now, for change tracking ([Workspace.storedItem]). When the storage doesn't answer, it looks
 * like nothing is there; [requireSeen] tells the two apart.
 */
interface StoredItem {
    val exists: Boolean
    val isDirectory: Boolean
    val isFile: Boolean get() = exists && !isDirectory
    val length: Long

    /** Throws when the storage couldn't be asked what is there. */
    fun requireSeen() = Unit

    fun open(): InputStream

    /** Moves it to the trash (undoing a file a change created). */
    fun trash(reason: TrashEntry.Reason): TrashEntry

    /** Every chat that had read it must read it again ([FileReads.invalidate]). */
    fun invalidate(reads: FileReads)
}

internal class FileItem(private val ws: Workspace, val file: File) : StoredItem {
    override val exists get() = file.exists()
    override val isDirectory get() = file.isDirectory
    override val length get() = file.length()
    override fun open(): InputStream = file.inputStream()
    override fun trash(reason: TrashEntry.Reason) = ws.trash(file, reason)
    override fun invalidate(reads: FileReads) = reads.invalidate(file)
}

/**
 * The file layer for connected folders (docs/design/connected-folders.md). The file tools reach a
 * folder the user connected as `folders/<name>/…`:
 *
 * - **Paths** are checked here and nowhere else: `..`, backslashes and NULs are refused, and a project
 *   chat sees only the folders linked to its project. A tree is walked from its top by name, so nothing
 *   outside the grant can be named.
 * - **Rules:** a read-only folder refuses every change, and so do hidden files and folders (`.obsidian`,
 *   `.git`, `.trash`) unless the user allowed them. Names SAF or FAT storage would refuse are refused
 *   up front.
 * - **Speed:** SAF answers one IPC per folder, so listings are kept for [LISTING_TTL_MS] (another app or
 *   Syncthing may change files, so never longer) and dropped on every change Locus makes; walks for
 *   find and search stop at [MAX_WALK].
 * - **Undo:** before-copies go to the workspace trash ([Workspace.keep]), so per-file undo and the
 *   changes card work as they do for workspace files.
 */
class ConnectedFiles internal constructor(
    private val source: ConnectedFolderSource,
    private val ws: Workspace,
    private val clock: () -> Long,
) {
    /** A path inside a connected folder: [segments] below its top. */
    data class Target(val folder: ConnectedFolder, val segments: List<String>) {
        /** The path as the agent writes it. */
        val path: String get() = (listOf(ConnectedFolders.PREFIX, folder.name) + segments).joinToString("/")
        val name: String get() = segments.lastOrNull() ?: folder.name
        val parent: Target? get() = if (segments.isEmpty()) null else Target(folder, segments.dropLast(1))
        fun child(name: String) = Target(folder, segments + name)

        /** The key [FileReads] knows it by: stable while the folder stays connected. */
        val readKey: String get() = "connected:${folder.id}/${segments.joinToString("/")}"

        /** The key [FileOrigins] knows it by. */
        val originKey: String get() = "/$readKey".trimEnd('/')
    }

    /** Every connected folder, whatever the chat. */
    fun all(): List<ConnectedFolder> = runCatching { source.folders() }.getOrDefault(emptyList())

    /** The folders the running chat sees: all outside projects, the linked ones in a project chat. */
    fun visible(): List<ConnectedFolder> = all().filter { ConnectedFolders.visibleIn(it, ChatScope.current()?.projectId) }

    private fun parts(path: String): List<String> =
        path.trim().removePrefix("/").split('/').filter { it.isNotEmpty() && it != "." }

    /** Whether [path] names a connected folder or something in one (any folder, any chat). */
    fun claims(path: String): Boolean {
        val p = parts(path)
        return p.size >= 2 && p[0] == ConnectedFolders.PREFIX && all().any { it.name == p[1] }
    }

    /** Whether [path] is `folders` itself, where the connected folders are listed. */
    fun isTop(path: String): Boolean = parts(path) == listOf(ConnectedFolders.PREFIX) && all().isNotEmpty()

    /** The connected folders this chat sees whose path (`folders/<name>`) appears in [text]. */
    fun mentionedIn(text: String): List<String> =
        visible().map { it.name }.filter { name -> Regex("(^|[^A-Za-z0-9._-])${ConnectedFolders.PREFIX}/${Regex.escape(name)}(?![A-Za-z0-9._-])").containsMatchIn(text) }

    /** What another tool says when it's given a connected folder's path. */
    fun notReachable(path: String): String =
        "'$path' is in a connected folder (a folder on the phone the user granted through Android's storage access), not a file on disk. " +
            "Only the file tools (list_files, read_file, find_files, search_files, write_file, edit_file, multi_edit, make_directory, copy_path, " +
            "move_path, delete_path) reach it. Linux and run_command can't see it: copy files into the workspace with copy_path to use them there."

    /**
     * The connected path [path] names, or null when it isn't one (a workspace path). Throws for a path
     * that climbs out with `..`, has a backslash or NUL, or names a folder this project chat doesn't see.
     */
    fun target(path: String): Target? {
        val p = parts(path)
        if (p.size < 2 || p[0] != ConnectedFolders.PREFIX) return null
        val folder = all().firstOrNull { it.name == p[1] } ?: return null
        if (!ConnectedFolders.visibleIn(folder, ChatScope.current()?.projectId)) {
            throw ToolException("'${ConnectedFolders.pathOf(folder)}' isn't linked to this project. The user can link it in Workspace → Connected folders.")
        }
        return Target(folder, checkSegments(path, p.drop(2)))
    }

    /** [target] for a stored path (change records, trash), whatever the chat; never throws for visibility. */
    fun storedTarget(path: String): Target? {
        val p = parts(path)
        if (p.size < 2 || p[0] != ConnectedFolders.PREFIX) return null
        val folder = all().firstOrNull { it.name == p[1] } ?: return null
        return Target(folder, runCatching { checkSegments(path, p.drop(2)) }.getOrNull() ?: return null)
    }

    private fun checkSegments(path: String, segments: List<String>): List<String> {
        if (segments.any { it == ".." }) throw ToolException("'$path' climbs out of the connected folder with '..'. Locus never goes outside a folder the user granted.")
        if (segments.any { '\\' in it || '\u0000' in it }) throw ToolException("'$path' has a backslash or a NUL in it, which no folder name can.")
        return segments
    }

    // ---- Rules

    /** Why the agent may not change [t], or null. */
    fun writeProblem(t: Target): String? {
        if (t.folder.readOnly) {
            return "${ConnectedFolders.pathOf(t.folder)} is read-only for Locus. The user can let Locus change it in Workspace → Connected folders."
        }
        val hidden = t.segments.firstOrNull { it.startsWith(".") }
        if (hidden != null && !t.folder.hiddenWritable) {
            return "'${t.path}' is in a hidden file or folder ($hidden), which is read-only: apps keep their settings and history there (.obsidian, .git, .trash). " +
                "The user can allow changes there in Workspace → Connected folders."
        }
        return null
    }

    fun requireWritable(t: Target) {
        writeProblem(t)?.let { throw ToolException(it) }
    }

    // ---- Reading

    private class Listing(val at: Long, val entries: List<DocEntry>, val all: Boolean)

    private val ownWrites = OwnWrites()

    private val listings = object : LinkedHashMap<String, Listing>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Listing>) = size > MAX_LISTINGS
    }

    private fun key(t: Target) = t.folder.id + "/" + t.segments.joinToString("/")

    /** Forgets cached listings of [t] and everything below it (after a change Locus made). */
    fun forget(t: Target) {
        val k = key(t)
        synchronized(listings) { listings.keys.removeAll { it == k || it.startsWith("$k/") } }
        tree(t).forget(t.segments)
    }

    /**
     * The children of folder [t], from a listing at most [LISTING_TTL_MS] old unless [fresh]. [all]: throws when some
     * may be missing from it ([DocTree.listAll]), for deletes, moves and copies.
     */
    fun list(t: Target, fresh: Boolean = false, all: Boolean = false): List<DocEntry> {
        val k = key(t)
        if (!fresh) synchronized(listings) { listings[k]?.takeIf { clock() - it.at in 0 until LISTING_TTL_MS && (it.all || !all) }?.let { return it.entries } }
        val entries = provider(t) { if (all) tree(t).listAll(t.segments) else tree(t).list(t.segments) }
        synchronized(listings) { listings[k] = Listing(clock(), entries, all) }
        return entries
    }

    /** What is in folder [t] now, and whether that is all of it. */
    private fun look(t: Target): Listing {
        val whole = runCatching { list(t, fresh = true, all = true) }.getOrNull()
        return Listing(clock(), whole ?: list(t, fresh = true), all = whole != null)
    }

    /** What is at [t], or null when nothing is. [all]: "nothing" is only said from a listing with everything in it. */
    fun stat(t: Target, fresh: Boolean = false, all: Boolean = false): DocEntry? {
        val parent = t.parent ?: return provider(t) { tree(t).root() }
        val siblings = try {
            list(parent, fresh)
        } catch (e: ToolException) {
            // A missing folder on the way means a missing file, not an error.
            if (stat(parent, fresh, all) == null) return null else throw e
        }
        val e = siblings.firstOrNull { it.name == t.name }
        // Asked for again only when it seems missing: then the listing must be whole.
        return if (e == null && all) list(parent, fresh = true, all = true).firstOrNull { it.name == t.name } else e
    }

    /** Whether [a] and [b], two connected folders, are or may be one inside the other. */
    fun overlap(a: ConnectedFolder, b: ConnectedFolder): Boolean {
        if (a.id == b.id) return false
        val first = source.tree(a)
        val second = source.tree(b)
        return first.mayHold(second) || second.mayHold(first)
    }

    /** [overlap] for two connected folders by id, whatever its case, as [FolderOverlaps] asks. False when one isn't connected any more. */
    internal fun overlap(id: String, other: String): Boolean {
        val (a, b) = listOf(id, other).map { one -> all().firstOrNull { it.id.equals(one, ignoreCase = true) } }
        return a != null && b != null && overlaps.of(a, b)
    }

    private val overlaps = FolderOverlaps(clock) { a, b ->
        val (first, second) = source.tree(a) to source.tree(b)
        val said = listOf(first.holds(second), second.holds(first))
        if (true in said) true else false.takeIf { null !in said }
    }

    fun existing(t: Target): DocEntry = stat(t) ?: throw ToolException("'${t.path}' does not exist.")

    fun open(t: Target): InputStream = provider(t) { tree(t).open(t.segments) }

    /** [DocTree.uriOf] for [t]. */
    fun uriOf(t: Target): String? = runCatching { provider(t) { tree(t).uriOf(t.segments) } }.getOrNull()

    /** [t]'s bytes, refusing a file over [max]. */
    fun readBytes(t: Target, max: Long = MAX_FILE_BYTES): ByteArray = open(t).use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > max) throw ToolException("'${t.path}' is over ${max / 1024 / 1024} MB, too large for the file tools in a connected folder.")
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }

    /** Whether the file at [t] looks like text (no NUL in its first 4 KB). */
    fun isText(t: Target): Boolean = runCatching {
        open(t).use { input ->
            val head = ByteArray(4096)
            var read = 0
            while (read < head.size) {
                val n = input.read(head, read, head.size - read)
                if (n < 0) break
                read += n
            }
            (0 until read).none { head[it] == 0.toByte() }
        }
    }.getOrDefault(false)

    /** Records that [chat] has seen [t] with [bytes] (just read or written). */
    fun recordRead(reads: FileReads, chat: String, t: Target, bytes: ByteArray) {
        val e = stat(t, fresh = true) ?: return
        reads.record(chat, t.readKey, e.modified, bytes.size.toLong(), sha256(bytes))
    }

    /** [FileReads.state] for [t], from a fresh look, so a change another app just made is seen. */
    fun readState(reads: FileReads, chat: String, t: Target): FileReads.State {
        val e = stat(t, fresh = true) ?: return FileReads.State.NEW_FILE
        if (e.isDirectory) return FileReads.State.NEW_FILE
        return reads.state(chat, t.readKey, e.modified, e.size) { sha256(readBytes(t)) }
    }

    /**
     * Files below [t] (or [t] itself for a file), breadth first, skipping hidden folders and the
     * dependency folders the workspace walk skips unless [includeIgnored]; at most [max] are listed.
     */
    fun walk(t: Target, includeIgnored: Boolean, max: Int = MAX_WALK): Walk {
        val top = existing(t)
        if (!top.isDirectory) return Walk(listOf(t to top), capped = false)
        val found = mutableListOf<Pair<Target, DocEntry>>()
        val queue = ArrayDeque(listOf(t))
        var visited = 0
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            for (child in list(dir).sortedBy { it.name }) {
                if (++visited > max) return Walk(found, capped = true)
                val at = dir.child(child.name)
                if (child.isDirectory) {
                    if (includeIgnored || (!child.name.startsWith(".") && child.name !in CodeFiles.IGNORED_DIRS)) queue += at
                } else {
                    found += at to child
                }
            }
        }
        return Walk(found, capped = false)
    }

    class Walk(val files: List<Pair<Target, DocEntry>>, val capped: Boolean)

    // ---- Changing

    /** Makes folder [t] and any missing parents, each added to [made]. */
    internal fun mkdirs(t: Target, made: Made = Made()) {
        var at = Target(t.folder, emptyList())
        for (segment in t.segments) {
            val next = at.child(segment)
            val before = look(at)
            val e = before.entries.firstOrNull { it.name == segment }
            when {
                e == null -> {
                    if (!made.keptNames) checkName(next)
                    val got = creating(next, before) { tree(next).createDirectory(at.segments, segment) }
                    forget(at)
                    if (got != segment) {
                        val left = dropMisnamed(at, got, before)
                        throw ToolException("The storage app wouldn't make the folder '${next.path}' (it answered with '$got' instead, so a name that differs only in case may exist). Pick another name.$left")
                    }
                    made += TransferEnd(next, null)
                }
                !e.isDirectory -> throw ToolException("'${next.path}' is a file, not a folder.")
            }
            at = next
        }
    }

    /** Writes [bytes] to file [t], making it and its folders if missing. Returns whether it existed. */
    fun writeFile(t: Target, bytes: ByteArray): Boolean = write(t) { bytes.inputStream() }

    /**
     * Streams [content] into file [t], making it and its folders if missing; what it makes is added to [made]. With
     * [createNew], a file that is there already is refused and left alone. Returns whether it existed.
     */
    internal fun write(t: Target, made: Made = Made(), createNew: Boolean = false, content: () -> InputStream): Boolean {
        val parent = t.parent ?: throw ToolException("'${t.path}' is the connected folder itself.")
        mkdirs(parent, made)
        val before = look(parent)
        val e = before.entries.firstOrNull { it.name == t.name }
        val problem = when {
            e == null -> null
            e.isDirectory -> "'${t.path}' is a folder."
            createNew -> "'${t.path}' was made by something else meanwhile, so it was left alone."
            !e.canWrite -> "The storage app that holds ${ConnectedFolders.pathOf(t.folder)} doesn't let apps change '${t.path}'."
            else -> null
        }
        if (problem != null) throw ToolException(problem)
        if (e == null) createFile(t, parent, before, made)
        ownWrites.forget(key(t))
        try {
            OwnWrites.Hashed(content()).use {
                provider(t) { tree(t).write(t.segments, it) }
                ownWrites.wrote(key(t), it)
            }
        } finally {
            forget(parent)
            // As this call left it: a file another app changes after that isn't this call's to clear.
            if (TransferEnd(t, null) in made) made.left(TransferEnd(t, null), runCatching { stat(t, fresh = true) }.getOrNull()?.let(Survey::Item))
        }
        return e != null
    }

    private fun createFile(t: Target, parent: Target, before: Listing, made: Made) {
        if (!made.keptNames) checkName(t)
        val got = creating(t, before) { tree(t).createFile(parent.segments, t.name) }
        if (got != t.name) {
            val left = dropMisnamed(parent, got, before)
            throw ToolException(
                "The storage app wouldn't create '${t.path}' under that name (it answered with '$got'), so a file whose name differs only in case " +
                    "probably exists. Read the folder with list_files and use that file's exact name.$left",
            )
        }
        made += TransferEnd(t, null)
    }

    /**
     * Runs [create], which makes [t] where [before], a listing from just now, had nothing. A storage app can report an
     * error after making it: what is there then goes again if it's empty, else the error says that something is there.
     */
    private fun creating(t: Target, before: Listing, create: () -> String): String = try {
        provider(t, create)
    } catch (e: ToolException) {
        forget(t.parent!!)
        val left = runCatching {
            val now = stat(t, fresh = true, all = true)
            // Only when the listing before was whole: otherwise it may have been there all along.
            if (now != null && before.all && isEmpty(t, now)) dropMade(t, Survey.Item(now))
            now != null && stat(t, fresh = true) != null
        }.getOrDefault(false)
        throw if (left) ToolException("${e.message} Something is at '${t.path}' now; it may be an empty item the storage app left.").apply { initCause(e) } else e
    }

    private fun isEmpty(t: Target, e: DocEntry): Boolean =
        if (e.isDirectory) list(t, fresh = true, all = true).isEmpty() else e.size <= 0 && open(t).use { it.read() < 0 }

    /** Removes [t], which a copy that failed made and left as [left]: a folder only while nothing is in it, a file only while it is the same. */
    internal fun dropMade(t: Target, left: Survey.Item?) {
        forget(t.parent!!)
        try {
            val e = stat(t, fresh = true)
            val same = if (e?.isDirectory == true) list(t, fresh = true, all = true).isEmpty() else e != null && Survey.Item(e) == left
            if (same) provider(t) { tree(t).delete(t.segments) }
        } finally {
            forget(t.parent!!)
            forget(t)
        }
    }

    /**
     * Removes the file or folder a provider just made in [parent] under another name ([got]) than asked. Something
     * that was there [before] the call is the user's own, whatever the provider answered: it is left alone. Returns what
     * the error should add about an item that may still be there.
     */
    private fun dropMisnamed(parent: Target, got: String, before: Listing): String {
        forget(parent)
        if (before.entries.any { it.name == got }) return ""
        // Without the whole listing it may have been there all along.
        if (before.all) runCatching { tree(parent).delete(parent.segments + got) }
        forget(parent)
        val gone = runCatching { stat(parent.child(got), fresh = true, all = true) == null }.getOrDefault(false)
        return if (gone) "" else " '${parent.child(got).path}' may be an empty item it made just now; Locus left it there."
    }

    /**
     * Copies what's at [t] into the trash and deletes it. A folder is refused when it's too large to keep. When the
     * delete fails, the copy goes again only if everything is still in place; else it stays ([PartlyDeletedException]).
     */
    fun trash(t: Target, reason: TrashEntry.Reason): TrashEntry = trash(t, reason, copied = null)

    /** [trash], refused when what is at [t] isn't as it was when it was [copied]. */
    internal fun trash(t: Target, reason: TrashEntry.Reason, copied: Copied?): TrashEntry {
        val entry = keep(t, deletable(t), reason, copied)
        try {
            provider(t) { tree(t).delete(t.segments) }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            afterFailedDelete(t, entry, e)
        } finally {
            forget(t.parent!!)
            forget(t)
        }
        ownWrites.forget(key(t))
        ws.origins.forget(t.originKey)
        return entry
    }

    private fun deletable(t: Target): DocEntry {
        if (t.segments.isEmpty()) throw ToolException("A connected folder itself can't be deleted from Locus; the user can disconnect it in Workspace → Connected folders.")
        // Copied from a fresh look: a file another app added a moment ago must be in the copy.
        forget(t)
        val e = stat(t, fresh = true)
        val problem = when {
            e == null -> "'${t.path}' does not exist."
            !e.canDelete -> "The storage app that holds ${ConnectedFolders.pathOf(t.folder)} doesn't let apps delete '${t.path}'."
            else -> return e
        }
        throw ToolException(problem)
    }

    /** Some storage apps report an error though they deleted all or part of [t]: what is there now decides, not the error. */
    private fun afterFailedDelete(t: Target, entry: TrashEntry, error: Exception) {
        forget(t.parent!!)
        forget(t)
        val now = runCatching { stat(t, fresh = true, all = true) }
        // It's gone, as asked.
        if (now.isSuccess && now.getOrNull() == null) return
        if (!runCatching { now.getOrThrow() != null && isWhole(t, ws.trashPayload(entry.id)!!) }.getOrDefault(false)) throw PartlyDeletedException(t.path, error)
        ws.purgeTrash(entry.id)
        throw error
    }

    /** Whether [t] holds everything the copy [kept] on disk does, from a fresh look ([Survey.isIn]). */
    internal fun isWhole(t: Target, kept: File): Boolean {
        val there = survey(t, maxFiles = Int.MAX_VALUE).items
        // Links, sockets and pipes are left out of a connected folder.
        val wanted = Survey.of(kept).items.keys.filterTo(HashSet()) { path -> File(kept, path).let { !FileTrees.isLink(it) && !isSpecial(it) } }
        return there.keys.containsAll(wanted) && Survey(there.filterKeys { it in wanted }).isIn(kept, originals(t))
    }

    private fun originals(t: Target) = object : Survey.Originals {
        override fun open(path: String) = this@ConnectedFiles.open(below(t, path))
        override fun wroteLast(path: String, copy: File) = ownWrites.holds(key(below(t, path)), copy)
    }

    private fun below(t: Target, path: String) = if (path.isEmpty()) t else Target(t.folder, t.segments + path.split('/'))

    /** Keeps a copy of file [t] before it is overwritten. */
    fun backup(t: Target, reason: TrashEntry.Reason): TrashEntry = keep(t, existing(t), reason)

    /**
     * Copies [t] into the trash, and looks at it again afterwards: a copy that isn't whole, or misses what another app
     * changed meanwhile, goes and this throws, so nothing is deleted or overwritten on the strength of it.
     */
    private fun keep(t: Target, e: DocEntry, reason: TrashEntry.Reason, copied: Copied? = null): TrashEntry {
        val before = survey(t)
        // Some storage apps list "now" as the time of every file, or a size that is late: for a file, the bytes decide.
        val doubted = copied?.takeIf { it.seen != before }
        if (doubted != null && !before.isFile) throw ChangedMeanwhileException(t.path)
        return ws.keep(t.path, t.folder.id, reason, e.isDirectory) { payload ->
            Copying(ws, this, CopyLimits().takeIf { e.isDirectory }).copy(TransferEnd(t, null), TransferEnd(null, payload))
            if (doubted != null && !FailedWrites.same(doubted.open(), payload.inputStream())) throw ChangedMeanwhileException(t.path)
            requireKept(t, before, payload)
        }
    }

    /** Throws unless [payload] is a whole copy of [t], which was as [before] when the copy began, and still is. */
    private fun requireKept(t: Target, before: Survey, payload: File) {
        val now = survey(t)
        val changed = now != before
        val whole = (!changed || (before.isFile && now.isFile)) && now.isIn(payload, originals(t), byBytes = changed)
        if (whole) return
        throw if (changed) {
            ChangedMeanwhileException(t.path)
        } else {
            ToolException("Locus couldn't read all of '${t.path}' into the trash, so it wasn't changed. Try again, or ask the user to do this in their Files app.")
        }
    }

    /** What a move copied: the source as [seen] before, and with [open] the copy of it, when that is a file. */
    internal class Copied(val seen: Survey, val open: () -> InputStream)

    /**
     * What is at [t] and below it now. Refuses a folder with an incomplete listing, or one that lists a name that can't be
     * a file's, or one name twice: items are found by name, so a copy would miss one of them.
     */
    internal fun survey(t: Target, maxFiles: Int = MAX_KEPT_FILES): Survey {
        val top = stat(t, fresh = true) ?: throw ToolException("'${t.path}' does not exist.")
        val items = LinkedHashMap<String, Survey.Item>().apply { put("", Survey.Item(top)) }
        val queue = ArrayDeque(if (top.isDirectory) listOf(t) else emptyList())
        var files = 0
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            for (e in plainList(dir, fresh = true)) {
                val at = dir.child(e.name)
                items[at.segments.drop(t.segments.size).joinToString("/")] = Survey.Item(e)
                if (e.isDirectory) queue += at else files++
            }
            if (files > maxFiles) throw ToolException(CopyLimits.tooLarge(t.path))
        }
        return Survey(items)
    }

    /** [list] of everything, refused when an item in it couldn't be told apart or named; see [survey]. */
    internal fun plainList(dir: Target, fresh: Boolean = false): List<DocEntry> {
        val names = HashSet<String>()
        val entries = list(dir, fresh, all = true)
        for (e in entries) {
            val why = when {
                e.name in UNUSABLE_NAMES || '/' in e.name || '\u0000' in e.name -> "lists an item with a name Locus can't use"
                !names.add(e.name) -> "lists '${e.name}' twice"
                else -> continue
            }
            throw ToolException("The storage app $why in '${dir.path}', so Locus can't be sure to keep all of it. Ask the user to do this in their Files app.")
        }
        return entries
    }

    /**
     * Renames [t] within its folder to [name] (the provider's own rename: no copy). Returns where it is now, which may be
     * another name: a provider picks a free one when it thinks [name] is taken. Storage that ignores case thinks so of a
     * change of case alone, so that is asked again from the name it picked, which leaves [name] free.
     */
    fun rename(t: Target, name: String): Target {
        val parent = t.parent!!
        checkName(parent.child(name))
        var got = provider(t) { tree(t).rename(t.segments, name) }
        forget(parent)
        forget(t)
        if (got != name && got != t.name && name.equals(t.name, ignoreCase = true)) {
            got = runCatching { tree(t).rename(parent.segments + got, name) }.getOrDefault(got)
            forget(parent)
        }
        if (got == t.name) throw ToolException("The storage app kept the name of '${t.path}'.")
        ownWrites.moved(key(t), key(parent.child(got)))
        ws.origins.copied(t.originKey, parent.child(got).originKey)
        ws.origins.forget(t.originKey)
        return parent.child(got)
    }

    /**
     * Puts trash entry [entry] (kept by [keep]) back from [payload]; what is there now goes to the trash first. If that
     * fails, what was there comes back; if it can't, it stays in the trash and this throws [RestoreIncompleteException].
     */
    internal fun restore(entry: TrashEntry, payload: File) {
        val folder = all().firstOrNull { it.id == entry.folderId }
            ?: throw ToolException("${entry.originalPath} was in a folder that is no longer connected. Connect it again to restore this.")
        val p = parts(entry.originalPath)
        if (p.size < 3 || p[1] != folder.name) throw ToolException("${entry.originalPath} was in a folder that is now connected under another name.")
        replace(Target(folder, checkSegments(entry.originalPath, p.drop(2))), payload, entry.id)
    }

    /** Puts [payload], kept in trash entry [id], at [t]. */
    private fun replace(t: Target, payload: File, id: String) {
        val displaced = if (stat(t, fresh = true, all = true) != null) trash(t, TrashEntry.Reason.MOVED_OVER) else null
        val placing = Copying(ws, this, limits = null, Made(keptNames = true))
        runCatching {
            ws.origins.copied(FileOrigins.kept(id), t.originKey)
            placing.copy(TransferEnd(null, payload), TransferEnd(t, null))
        }.onFailure { e ->
            placing.clear()
            throw if (runCatching { bringBack(t, displaced) }.isSuccess) e else RestoreIncompleteException(t.path, displaced != null, e)
        }
        requireWhole(t, payload, replaced = displaced != null)
    }

    /** Throws, so that the copy [kept] stays in the trash, unless [t] is seen to hold all of it: a storage app can fail after it took the last byte. */
    private fun requireWhole(t: Target, kept: File, replaced: Boolean = false) {
        val problem = runCatching { if (isWhole(t, kept)) null else ToolException("the storage app shows something else there than was written") }.getOrElse { it }
        if (problem != null) {
            throw RestoreIncompleteException(
                t.path, kept = true, problem,
                "'${t.path}' was put back, but Locus couldn't confirm that all of it is there (${problem.message}). Its copy stays in the workspace trash." +
                    if (replaced) " So does what was there before." else "",
            )
        }
    }

    /**
     * Puts [displaced], which made way for something at [t], there again. Throws, and leaves its copy in the trash, when
     * it can't, or can't see that all of it is there.
     */
    internal fun bringBack(t: Target, displaced: TrashEntry?) {
        forget(t.parent!!)
        if (stat(t, fresh = true, all = true) != null) throw ToolException("Something is at '${t.path}'.")
        if (displaced == null) return ws.origins.forget(t.originKey)
        val payload = ws.trashPayload(displaced.id) ?: throw ToolException("Its copy is gone.")
        val placing = Copying(ws, this, limits = null, Made(keptNames = true))
        runCatching {
            ws.origins.copied(FileOrigins.kept(displaced.id), t.originKey)
            placing.copy(TransferEnd(null, payload), TransferEnd(t, null))
        }.onFailure { placing.clear() }.getOrThrow()
        requireWhole(t, payload)
        ws.purgeTrash(displaced.id)
    }

    /** [StoredItem] for [t], for change tracking. */
    fun item(t: Target): StoredItem = object : StoredItem {
        private val seen by lazy { runCatching { stat(t, fresh = true) } }
        private val e get() = seen.getOrNull()
        override val exists get() = e != null
        override val isDirectory get() = e?.isDirectory == true
        override val length get() = e?.size ?: 0
        override fun requireSeen() {
            seen.getOrThrow()
        }
        override fun open(): InputStream = this@ConnectedFiles.open(t)
        override fun trash(reason: TrashEntry.Reason) = this@ConnectedFiles.trash(t, reason)
        override fun invalidate(reads: FileReads) = reads.invalidate(t.readKey)
    }

    // ---- Names and errors

    /** Refuses a name SAF or FAT storage (SD cards) would reject or change. */
    fun checkName(t: Target) {
        nameProblem(t.name)?.let { throw ToolException("Can't name '${t.path}': $it") }
    }

    private fun tree(t: Target): DocTree = source.tree(t.folder)

    /** Runs [block] against [t]'s provider, turning its failures into what the agent should do. */
    private inline fun <T> provider(t: Target, block: () -> T): T = try {
        block()
    } catch (e: DocTreeException) {
        throw ToolException(describe(t, e))
    } catch (e: SecurityException) {
        throw ToolException(describe(t, DocTreeException(DocTreeException.Problem.PERMISSION_LOST, e.message.orEmpty())))
    }

    private fun describe(t: Target, e: DocTreeException): String {
        val top = ConnectedFolders.pathOf(t.folder)
        return when (e.problem) {
            DocTreeException.Problem.PERMISSION_LOST ->
                "Locus no longer has access to $top (the permission was removed, or the folder was moved). Ask the user to reconnect it in Workspace → Connected folders."
            DocTreeException.Problem.GONE ->
                "$top is gone: the folder was deleted, or the storage it was on (an SD card) was removed. Ask the user to reconnect it in Workspace → Connected folders."
            DocTreeException.Problem.NOT_FOUND -> "'${t.path}' does not exist (any more). Another app may have moved or deleted it."
            DocTreeException.Problem.UNSUPPORTED -> "The storage app that holds $top doesn't support this for '${t.path}'${e.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "."}"
            DocTreeException.Problem.REJECTED -> "The storage app refused '${t.path}'${e.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "."}"
            DocTreeException.Problem.FAILED -> "Couldn't reach '${t.path}': ${e.message ?: "the storage app failed"}."
        }
    }

    companion object {
        /** How long a folder listing is trusted: other apps (Syncthing, Obsidian) change files too. */
        const val LISTING_TTL_MS = 3_000L

        /** [Target.originKey] for the item at [path] (`folders/<name>/…`) in the folder [folderId]. */
        internal fun originKey(folderId: String, path: String): String =
            (listOf("/connected:$folderId") + path.split('/').filter { it.isNotEmpty() && it != "." }.drop(2)).joinToString("/")

        const val MAX_LISTINGS = 256

        /** Entries a find or search walks before it stops and says so. */
        const val MAX_WALK = 5_000

        /** The largest file the tools read or write in a connected folder. */
        const val MAX_FILE_BYTES = 10L * 1024 * 1024

        /** What a deleted folder's trash copy (and a copy between places) may hold. */
        const val MAX_KEPT_FILES = 2_000
        const val MAX_KEPT_BYTES = 200L * 1024 * 1024

        /** `folders/<name>` when [path] is that or in it, whether or not such a folder is connected; else null. */
        fun topOf(path: String): String? =
            path.trim().split('/').filter { it.isNotEmpty() && it != "." }.takeIf { it.size >= 2 && it[0] == ConnectedFolders.PREFIX }?.take(2)?.joinToString("/")

        /** Names a listing can't hold for real; [plainList]. */
        private val UNUSABLE_NAMES = setOf("", ".", "..")

        private val FAT_FORBIDDEN = "\"*/:<>?\\|"

        /**
         * Why [name] can't be a file or folder name in a connected folder, or null. Covers what SAF and
         * FAT/exFAT (SD cards) refuse: `" * / : < > ? \ |`, control characters, `.` and `..`, a trailing
         * dot or space, and more than 255 bytes.
         */
        fun nameProblem(name: String): String? = when {
            name.isEmpty() || name == "." || name == ".." -> "that isn't a name."
            name.any { it.code < 0x20 || it.code == 0x7f } -> "it has control characters."
            name.any { it in FAT_FORBIDDEN } -> "storage like SD cards refuses the characters \" * / : < > ? \\ |."
            name.endsWith(".") || name.endsWith(" ") -> "a name can't end with a dot or a space there."
            name.toByteArray().size > 255 -> "it's longer than 255 bytes."
            else -> null
        }

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
