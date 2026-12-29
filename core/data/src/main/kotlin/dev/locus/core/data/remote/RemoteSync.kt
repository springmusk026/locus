package dev.locus.core.data.remote

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import dev.locus.core.model.NoFollowFiles
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * What both sides agreed on after the last sync, per file: the content hash, the phone's size and
 * modification time, and the machine's. A file whose stamps still match wasn't changed on that side;
 * the hash tells a real change from a touch. This is the "last agreed state" a three-way sync compares
 * against (Mutagen's term), kept on the phone only.
 */
@Serializable
data class SyncState(
    val hostId: String = "",
    val folder: String = "",
    val files: Map<String, Synced> = emptyMap(),
    /** Raised by every [SyncStore.save]; a journal is replayed only onto the state it was written against. */
    val gen: Long = 0,
    /** Changes a sync was about to make when it was cut off ([SyncStore]); the next sync settles them first. */
    val pending: Map<String, Pending> = emptyMap(),
) {
    /** [unsure]: the machine's file may have been edited since without its stamps showing it ([SyncRecheck]). */
    @Serializable
    data class Synced(val hash: String, val size: Long, val mtime: Long, val remoteSize: Long, val remoteMtime: Long, val unsure: Boolean = false)

    /**
     * What a sync is about to place at a path, journaled before it does: the content's [hash], plus the phone's
     * stamps for an [Kind.UPLOAD] or the machine's for a [Kind.PULL]. Deletes carry the agreed hash. A pull also
     * records the phone's file as it was right before it is replaced ([size], [mtime], [existed]), so the next sync
     * can tell "not applied" from "applied and touched since", and whether it replaced a [conflict]. An upload records
     * what it replaces the same way: [existed] when it expected a file there, with that file's [remoteSize] and
     * [remoteMtime] (#830). A [Kind.RENAME_REMOTE] is kept under the new name and says the old one in [from].
     */
    @Serializable
    data class Pending(
        val kind: Kind,
        val hash: String,
        val size: Long = 0,
        val mtime: Long = 0,
        val remoteSize: Long = 0,
        val remoteMtime: Long = 0,
        val existed: Boolean = true,
        val conflict: Boolean = false,
        val from: String? = null,
    ) {
        enum class Kind { UPLOAD, DELETE_REMOTE, PULL, DELETE_LOCAL, RENAME_REMOTE }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun read(file: File): SyncState? = runCatching { json.decodeFromString(serializer(), file.readText()) }.getOrNull()

        fun write(file: File, state: SyncState) {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(json.encodeToString(serializer(), state))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }
}

/** A file in the project folder on the phone. */
data class LocalFile(val file: File, val size: Long, val mtime: Long)

/** The project folder on the phone: what would be synced, and what is left out and why. */
data class LocalScan(
    val files: Map<String, LocalFile>,
    /** Secret files and folders, never copied. */
    val secrets: List<String>,
    /** Folders that stay on the phone (git, dependencies, builds, `.locusignore`). */
    val stays: List<String>,
    /** Files over [RemoteSync.MAX_FILE] bytes, left out. */
    val tooLarge: List<String>,
)

/**
 * The project folder on the machine, as listed over SFTP; null [files] when the folder doesn't exist yet.
 * [refused] are entries whose names can't be a file in a folder (`..`, a `/`, a NUL), never copied. [listings] are the
 * folders as listed, whatever is in them, by path in the project ("" for the project folder). [leftovers] are old copies
 * a sync put aside there ([SftpFs.OLD_PREFIX]) and never took away.
 */
data class RemoteScan(
    val files: Map<String, RemoteStat>?,
    val refused: List<String> = emptyList(),
    val listings: Map<String, List<RemoteEntry>> = emptyMap(),
    val leftovers: List<String> = emptyList(),
)

/** One change sync-back made on the phone, for change tracking. */
data class PulledChange(val path: String, val kind: Kind) {
    enum class Kind { CREATED, CHANGED, DELETED }
}

/**
 * What one sync did, for the line in the tool result. [refused] are files left alone because their
 * name or place on the phone isn't safe: a `..` or absolute name, or a folder on the way that is a link.
 */
data class SyncReport(
    val uploaded: Int = 0,
    val removedRemote: Int = 0,
    val pulled: List<PulledChange> = emptyList(),
    val skippedSecrets: Int = 0,
    val conflicts: List<String> = emptyList(),
    val refused: List<String> = emptyList(),
    /** Of [refused], files whose folder was replaced with a link while Locus read them (a program in Linux racing it). */
    val swapped: List<String> = emptyList(),
    /**
     * Files not uploaded because the machine already has a file at that path that the last agreed state doesn't know
     * (no state yet, or a file made there since): never overwritten. The sync back then brings the machine's copy to the
     * phone, and the phone's own goes to the workspace trash.
     */
    val keptOnMachine: List<String> = emptyList(),
    /**
     * Files the state knows that changed on the phone and on the machine since the last sync: not uploaded, so the
     * machine's version stays (and the command runs with it). The sync back then brings it to the phone, and the
     * phone's goes to the workspace trash. Files whose two new versions are the same aren't here.
     */
    val changedOnBoth: List<String> = emptyList(),
    /**
     * Files that couldn't be synced because a file and a folder have the same name (one on each side), or because
     * their names differ only in case on a machine whose disk ignores case. They stay as they are on both sides, and
     * are named again at each sync until the user resolves it.
     */
    val blocked: List<String> = emptyList(),
    /** Files deleted on the phone that changed on the machine since the last sync: not deleted there, so they come back. */
    val deletedHere: List<String> = emptyList(),
    /** Files deleted on the machine that changed on the phone since the last sync: the phone's stay, and go there again. */
    val deletedThere: List<String> = emptyList(),
    /** Old copies put aside on the machine that are still there ([RemoteScan.leftovers]): one may hold an edit made there. */
    val leftovers: List<String> = emptyList(),
)

/**
 * Incremental two-way sync of one project folder over SFTP (docs/design/remote-execution.md):
 * - **up**, before each command: files changed on the phone since the last agreed state are uploaded,
 *   and files deleted on the phone are deleted on the machine (only ones Locus had copied there).
 * - **down**, after it: files the command created, changed or deleted on the machine come back.
 *
 * A file changed on both sides (rare: the phone's side is synced right before each command) keeps the
 * machine's version on the phone, and the phone's goes to the workspace trash first, so nothing is lost.
 *
 * Each change is written to [journal] around making it, and both ways first settle what a sync that was cut off
 * had been about to do ([settle]), so a file already copied is known to the next sync (#808).
 *
 * Nothing is read or written outside the project folder on the phone ([local]): names from the machine
 * are checked before any file is hashed, written, backed up or deleted, and links are never followed,
 * neither a link to a file nor a folder on the way that is one.
 */
class RemoteSync(
    internal val fs: RemoteFs,
    localRoot: File,
    internal val remoteRoot: String,
    internal val rules: SyncRules,
    internal val secrets: Collection<String>,
    /**
     * Locus's private storage, outside the workspace, where each sync makes its own folder for downloads
     * to wait in before they're checked and put in place, and for snapshots of files edited while uploaded.
     */
    private val tmpParent: File,
    /**
     * The folder reads are checked from: the workspace, whose parent Linux can't name. Each file is opened
     * without following a link at its name or on the way, and must really be where it was named
     * ([NoFollowFiles.openRead]; docs/design/linux-isolation.md, "Closing the read race"). A file whose folder
     * was swapped for a link at the open is left out of the sync ([SyncReport.swapped]); the rest go on.
     */
    anchor: File,
    /** Where each change is written down around making it ([SyncStore.journal]). By default nowhere. */
    private val journal: SyncJournal = SyncJournal.NONE,
    /**
     * Told of each file that changed on both sides once [down] has replaced the phone's copy (it is in the trash), before
     * that is agreed; and by [settle] for one a sync cut off had replaced, so the user and the agent still hear of it.
     */
    private val onConflict: (path: String) -> Unit = {},
) {
    /** The project folder, links resolved: what every file must stay inside. */
    private val root: File = localRoot.canonicalFile

    private val anchor: File = anchor.canonicalFile

    /** For [down]'s `apply`: checks, right before it writes or deletes a file, that it is still the one [down] compared. */
    val compared = ComparedFile()

    /**
     * [path] (relative, `/`-separated) in the project folder on the phone, or null when it isn't safe to
     * read or write there: empty, absolute, with a NUL, a `.` or `..` part, a part that is a link (the sync
     * never follows links, as [scanLocal] doesn't), or a part that is a file where a folder should be.
     * Checked right before each operation; the file itself may not exist yet.
     */
    fun local(path: String): File? {
        if (!isSafeRelative(path)) return null
        var at = root
        for (part in path.split('/')) {
            at = File(at, part)
            val p = at.toPath()
            if (Files.isSymbolicLink(p)) return null
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) break
            if (at.path != File(root, path).path && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) return null
        }
        val file = File(root, path)
        // Belt and braces: whatever exists of it must resolve inside the project.
        if (!file.canonicalPath.startsWith(root.path + File.separator)) return null
        return file
    }

    /** [path] in the project folder on the machine. */
    internal fun remote(path: String) = "$remoteRoot/$path"

    /**
     * Opens [file] for reading without following a link in its place (O_NOFOLLOW) or a folder on the way
     * swapped for one since [local] checked it (#597).
     */
    internal fun open(file: File): InputStream = NoFollowFiles.openRead(anchor, file)

    /** [read]'s result, or null when the file at [path] was refused as read through a link; [path] then goes in [swapped]. */
    internal inline fun <T> checked(path: String, swapped: MutableCollection<String>, read: () -> T): T? =
        try {
            read()
        } catch (e: java.io.IOException) {
            if (!isLink(e)) throw e
            swapped += path
            null
        }

    /** Whether [e], or what caused it (an upload wraps its source's failure), is [NoFollowFiles]'s refusal. */
    internal fun isLink(e: Throwable): Boolean = generateSequence(e) { it.cause }.any { it is NoFollowFiles.LinkException }

    /** The phone's time from before anything is read there ([phoneMtime]). */
    internal val startedAt = System.currentTimeMillis()

    fun scanLocal(): LocalScan {
        val files = linkedMapOf<String, LocalFile>()
        val secret = mutableListOf<String>()
        val stays = mutableListOf<String>()
        val large = mutableListOf<String>()
        fun walk(dir: File, prefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                val path = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                // Links aren't followed: one could point outside the project folder.
                if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
                val isDir = child.isDirectory
                when (rules.skip(path, isDir)) {
                    SyncRules.Skip.SECRET -> { secret += path; continue }
                    SyncRules.Skip.STAYS -> { stays += path; continue }
                    null -> Unit
                }
                if (isDir) {
                    walk(child, path)
                } else if (child.isFile) {
                    if (child.length() > MAX_FILE) large += path
                    else files[path] = LocalFile(child, child.length(), child.lastModified())
                }
            }
        }
        walk(root, "")
        return LocalScan(files, secret, stays, large)
    }

    /**
     * Lists the project folder on the machine level by level, several folders at once: a deep tree costs
     * a round trip per level rather than per folder. A project larger than [ScanLimit] is refused with a [ToolException].
     */
    suspend fun scanRemote(): RemoteScan {
        val top = fs.list(remoteRoot) ?: return RemoteScan(null)
        val files = linkedMapOf<String, RemoteStat>()
        val refused = mutableListOf<String>()
        val listings = HashMap<String, List<RemoteEntry>>()
        val leftovers = mutableListOf<String>()
        val limit = ScanLimit(remoteRoot)
        // (folder on the machine, its path in the project with a trailing '/', its entries)
        var level = listOf(Triple(remoteRoot, "", top))
        while (level.isNotEmpty()) {
            val folders = mutableListOf<Pair<String, String>>()
            for ((dir, prefix, entries) in level) {
                limit.add(prefix, entries)
                listings[prefix.removeSuffix("/")] = entries
                for (e in entries.sortedBy { it.name }) {
                    // A name is one path part: a server sending "..", "a/b" or a NUL is refused, not followed.
                    if (!isSafeName(e.name)) {
                        refused += prefix + e.name
                        continue
                    }
                    // An upload's temporary file or backup (SftpFs.upload), not the project's.
                    if (e.name.startsWith(SftpFs.OLD_PREFIX)) leftovers += prefix + e.name
                    if (e.name.startsWith(SftpFs.PART_PREFIX) || e.name.startsWith(SftpFs.OLD_PREFIX)) continue
                    val path = prefix + e.name
                    when (e.kind) {
                        RemoteEntry.Kind.DIR -> if (rules.skip(path, true) == null) folders += "$dir/${e.name}" to "$path/"
                        RemoteEntry.Kind.FILE -> if (rules.skip(path, false) == null && e.stat.size <= MAX_FILE) files[path] = e.stat
                        RemoteEntry.Kind.OTHER -> Unit
                    }
                }
            }
            val listed = java.util.concurrent.ConcurrentHashMap<String, List<RemoteEntry>>()
            SftpTransfer.forEachConcurrent(folders, SftpTransfer.PARALLEL_REQUESTS) { (dir, _) ->
                fs.list(dir)?.let { listed[dir] = it }
            }
            level = folders.mapNotNull { (dir, prefix) -> listed[dir]?.let { Triple(dir, prefix, it) } }
        }
        return RemoteScan(files, refused, listings, leftovers)
    }

    /**
     * Finishes what a sync that was cut off had been about to do ([SyncState.pending]; [SyncSettle]): each change it
     * had made becomes agreed, the rest is dropped. [up] and [down] do this first; a link does it before it prunes.
     */
    suspend fun settle(state: SyncState): SyncState = SyncSettle(this, journal, onConflict).settle(state)

    /** Uploads what changed on the phone since [state] ([SyncUp]); returns the new state and what was done. */
    suspend fun up(state: SyncState, scan: LocalScan = scanLocal(), onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Pair<SyncState, SyncReport> =
        SyncUp(this, journal, settle(state), scan).run(onProgress)

    /**
     * Brings back what changed on the machine since [state] ([SyncDown]). [apply] makes each change on the phone
     * (through the workspace, so the old version goes to the trash and the change is tracked); it gets
     * the file on the phone, already checked to be inside the project ([local]), and the downloaded copy,
     * or null for a delete. Files over [MAX_FILE] stay on the machine; files whose names or places aren't
     * safe are left alone and named in [SyncReport.refused]. [apply] should call [ComparedFile.check] ([compared]) right before it changes the file.
     */
    suspend fun down(state: SyncState, apply: (path: String, target: File, downloaded: File?, kind: PulledChange.Kind) -> Unit): Pair<SyncState, SyncReport> =
        SyncDown(this, journal, onConflict, settle(state), apply).run()

    /**
     * A new folder for one sync's downloads under [tmpParent]. Folders left by a sync that never finished
     * (the process died) are removed once they're older than [STALE_SESSION], and so is the single
     * shared folder older versions used.
     */
    internal fun newSession(): File {
        tmpParent.mkdirs()
        val cutoff = System.currentTimeMillis() - STALE_SESSION
        tmpParent.listFiles()?.forEach { f ->
            val ours = f.isDirectory && (f.name == LEGACY_PULL || f.name.startsWith(SESSION_PREFIX))
            if (ours && (f.name == LEGACY_PULL || f.lastModified() < cutoff)) f.deleteRecursively()
        }
        return Files.createTempDirectory(tmpParent.toPath(), SESSION_PREFIX).toFile()
    }

    companion object {
        /** Files synced at once over the one connection, each with its own requests in flight. */
        const val PARALLEL_FILES = 4

        /** Up to this many files new to the state are looked up on the machine one by one; more take one scan. */
        const val STAT_ONE_BY_ONE = 64

        /** An mtime no file has: an entry agreed with it on a side is hashed again there at the next sync. */
        internal const val REHASH = -1L

        /** The buffer a download is written to the phone through. */
        internal const val DOWNLOAD_BUFFER = 256 * 1024

        /** Files larger than this aren't synced (as sftp_upload and sftp_download, 100 MB). */
        const val MAX_FILE = 100L * 1024 * 1024

        private const val SESSION_PREFIX = "pull-"
        private const val LEGACY_PULL = "pull"

        /** A download folder older than this was left by a sync that died: none takes that long. */
        private val STALE_SESSION = TimeUnit.HOURS.toMillis(6)

        /** A relative `/`-separated path whose every part is a plain name ([isSafeName]). */
        fun isSafeRelative(path: String): Boolean = path.isNotEmpty() && !path.startsWith('/') && path.split('/').all(::isSafeName)

        /** One path part: not empty, `.` or `..`, and without `/` or NUL. */
        fun isSafeName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

        fun sha256(file: File): String = file.inputStream().use(::sha256)

        fun sha256(input: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
            return hex(digest)
        }

        internal fun hex(digest: MessageDigest): String = digest.digest().joinToString("") { "%02x".format(it) }
    }
}
