package dev.locus.core.data.remote

import dev.locus.core.agent.ToolException
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * SFTP says when a file changed in whole seconds, so an edit of the same size in the second a file was written has the
 * stamps it had before (#822). Entries whose file could be edited so are kept [SyncState.Synced.unsure], as git does for
 * "racily clean" index entries: equal stamps don't vouch for them, and their content is compared instead, until a
 * comparison made in a later second of the machine's own clock ([RemoteFs.clock]) finds them unchanged.
 *
 * An entry is always compared before the machine's file is overwritten or deleted ([sameThere]). [SyncDown] compares the
 * newest few each time, for edits to bring back: at most [MAX_FILES] and [MAX_BYTES], so a sync never reads a whole
 * project. The rest stay unsure and get their turn at the next ones.
 */
internal class SyncRecheck(private val sync: RemoteSync, private val files: MutableMap<String, SyncState.Synced>) {
    /** The machine's time from before anything is read there: what was written later may be edited unseen ([canHide]). */
    private var now: Long? = null

    /** Asks the time, only when something is to be read, and compares what is [due]. */
    suspend fun run(remote: Map<String, RemoteStat>) {
        val due = due(remote)
        if (due.isEmpty() && remote.all { (path, stat) -> files[path]?.hasStamps(stat) == true }) return
        now = sync.fs.clock(sync.remoteRoot)
        compare(due)
    }

    /** Whether an entry agreed now with [stat] is unsure. */
    fun unsure(stat: RemoteStat) = canHide(stat.mtime, now)

    /** The unsure entries to compare now, newest on the machine first; the newest is taken whatever its size. */
    private fun due(remote: Map<String, RemoteStat>): List<String> {
        val unsure = files.filter { (path, known) -> known.unsure && remote[path]?.let(known::hasStamps) == true }
        var bytes = 0L
        return unsure.entries.sortedByDescending { it.value.remoteMtime }.take(MAX_FILES)
            .takeWhile { (_, known) -> (bytes == 0L || bytes + known.remoteSize <= MAX_BYTES).also { bytes += known.remoteSize } }
            .map { it.key }
    }

    /**
     * Compares [paths]. One with other content is marked as changed ([edited]); one with the known content is sure from
     * now on if it was written before [now]. One that can't be read stays unsure.
     */
    private suspend fun compare(paths: List<String>) {
        val hashes = ConcurrentHashMap<String, String>()
        SftpTransfer.forEachConcurrent(paths, SftpTransfer.PARALLEL_REQUESTS) { p -> sync.fs.hashOrNull(sync.remote(p))?.let { hashes[p] = it } }
        for ((path, hash) in hashes) {
            val known = files.getValue(path)
            files[path] = if (hash == known.hash) known.copy(unsure = canHide(known.remoteMtime, now)) else known.edited()
        }
    }

    companion object {
        const val MAX_FILES = 64
        const val MAX_BYTES = 8L * 1024 * 1024

        /** A file dated further ahead than this has a date of its own: an edit now gives it another. */
        private const val AHEAD_S = 3600L

        /** Whether an edit at the machine's time [now] (null: not known) or later could leave a file with [mtime] as it is. */
        fun canHide(mtime: Long, now: Long?): Boolean = now == null || mtime in now..now + AHEAD_S
    }
}

/** Whether the machine's file has the stamps it was agreed with. */
internal fun SyncState.Synced.hasStamps(stat: RemoteStat) = !stat.folder && stat.size == remoteSize && stat.mtime == remoteMtime

/** This entry once the machine's file was found to have other content under the same stamps: no file has these, so it counts as changed. */
internal fun SyncState.Synced.edited() = copy(remoteMtime = RemoteSync.REHASH)

/** Whether the machine's file at [path], with [stat], is still the [known] one, by its content when its stamps don't vouch for it. */
internal suspend fun RemoteSync.sameThere(path: String, known: SyncState.Synced, stat: RemoteStat): Boolean =
    known.hasStamps(stat) && (!known.unsure || fs.hashOrNull(remote(path)) == known.hash)

/** [hashOf], or null when the machine won't let the file be read. */
internal suspend fun RemoteFs.hashOrNull(path: String): String? = try {
    hashOf(path)
} catch (_: ToolException) {
    null
}

/**
 * How far apart two edits must be to surely give a phone file different mtimes: the kernel's clock tick is up to 10 ms on
 * internal storage, FAT and exFAT keep 2 seconds.
 */
private const val PHONE_TICK_MS = 2_000L

/** A phone file dated further ahead than this has a date of its own: an edit now gives it another. */
private const val PHONE_AHEAD_MS = 3_600_000L

/**
 * The mtime to agree a phone file with that has [mtime]: [RemoteSync.REHASH] when it was written so shortly before this
 * sync, or during it, that an edit after it was read could leave the same mtime (and size). The next sync then compares
 * its content. [SyncRecheck] is the same for the machine's side.
 */
internal fun RemoteSync.phoneMtime(mtime: Long): Long =
    if (mtime in startedAt - PHONE_TICK_MS..startedAt + PHONE_AHEAD_MS) RemoteSync.REHASH else mtime

/** What tells that a file on the phone was touched. */
internal data class PhoneStamps(val existed: Boolean, val size: Long, val mtime: Long) {
    companion object {
        fun of(file: File) = PhoneStamps(file.exists(), file.length(), file.lastModified())
    }
}

/** The phone's file a [SyncDown] is about to have replaced or deleted, as it was when it was compared. */
class ComparedFile {
    private var file: File? = null
    private var before: PhoneStamps? = null

    /** [file] was compared with these stamps; null [before]: it goes whatever it is now. */
    internal fun set(file: File, before: PhoneStamps?) {
        this.file = file
        this.before = before
    }

    /** Throws [PhoneChangedException] when [file] was edited since it was compared: a copy for the trash takes time. The sync then compares it again. */
    fun check(file: File) {
        if (file == this.file && before != null && PhoneStamps.of(file) != before) throw PhoneChangedException(file)
    }
}

/** The phone's [file] was edited after a sync back compared it and before it was replaced or deleted: it was left as it is. */
class PhoneChangedException(file: File) : java.io.IOException("${file.name} was edited on the phone meanwhile, so it wasn't replaced.")
