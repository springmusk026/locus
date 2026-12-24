package dev.locus.core.data.remote

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * A file that became a folder on the machine, or a folder that became a file, in one [SyncDown] (#831). What the
 * phone has in the way goes first, through [PhoneDeletes] (so into the trash), but only when it is all known files
 * with the known content: a phone file `config` before the machine's `config/app.yml` comes, or everything in a phone
 * folder `conf` (ignored files too) before the machine's file `conf`. Otherwise those machine files are [blocked] and
 * the phone's stay as they are.
 *
 * [allows] decides before the downloads; [clearWay] deletes after them, checking each hash again right before.
 */
internal class SyncDownKinds(
    private val sync: RemoteSync,
    private val journal: SyncJournal,
    private val files: MutableMap<String, SyncState.Synced>,
    private val phone: PhoneDeletes,
) {
    /** Machine files not brought to the phone, as a file and a folder have the same name. */
    val blocked = mutableSetOf<String>()

    /** Phone paths in the way that may go, with the machine files waiting for each. */
    private val clear = LinkedHashMap<String, MutableList<String>>()
    private val decided = HashMap<String, Boolean>()

    /**
     * Whether machine file [path] may come to the phone (now, or once what is in its way is cleared): null when its
     * place on the phone isn't safe (a link on the way), false when it is blocked.
     */
    fun allows(path: String): Boolean? {
        val local = sync.local(path)
        val way = if (local == null) fileAbove(path) else path.takeIf { local.isDirectory }
        return when {
            local == null && way == null -> null
            way == null -> true
            decided.getOrPut(way) { mayGo(way) } -> {
                clear.getOrPut(way) { mutableListOf() } += path
                true
            }
            else -> {
                block(way, listOf(path))
                false
            }
        }
    }

    /** The first folder of [path] that is a plain file on the phone (not a link), or null. */
    fun fileAbove(path: String): String? = RemoteNames.prefixes(path).dropLast(1)
        .takeWhile { sync.local(it) != null }
        .firstOrNull { Files.isRegularFile(checkNotNull(sync.local(it)).toPath(), LinkOption.NOFOLLOW_LINKS) }

    /** After the downloads: deletes what is in the way; what can't go now (edited meanwhile) blocks its machine files. */
    fun clearWay() {
        for ((way, waiting) in clear) {
            val local = sync.local(way)
            val cleared = when {
                local == null -> false
                local.isDirectory -> clearFolder(way, local)
                else -> deleteKnown(way, local)
            }
            if (!cleared) block(way, waiting)
        }
    }

    /** A phone file known with its known content and not left out by a rule now, or a folder holding only such files (and folders). */
    private fun mayGo(way: String): Boolean {
        val local = checkNotNull(sync.local(way))
        val inside = if (local.isDirectory) filesIn(way) else listOf(way)
        return inside != null && inside.all { p -> !sync.rules.skipsAny(p) && files[p]?.hash.let { it != null && it == hashOf(p) } }
    }

    private fun clearFolder(way: String, folder: File): Boolean {
        val inside = filesIn(way)
        val deleted = inside != null && inside.all { p -> sync.local(p)?.let { deleteKnown(p, it) } == true }
        // Only empty folders are removed: anything put there meanwhile keeps its folder, and the file stays blocked.
        if (deleted) {
            folder.walkBottomUp().onEnter { !Files.isSymbolicLink(it.toPath()) }
                .filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                .forEach { it.delete() }
        }
        return deleted && !folder.exists()
    }

    /** Deletes known [path] if it still has the known content; then it is forgotten. */
    private fun deleteKnown(path: String, local: File): Boolean {
        val known = files[path]
        val deleted = known != null && phone.delete(path, local, known.hash)
        if (deleted) forget(path)
        return deleted
    }

    /** The files in phone folder [way], ignored ones too; null when a link or anything but files and folders is in it. */
    private fun filesIn(way: String): List<String>? {
        val found = mutableListOf<String>()
        val queue = ArrayDeque(listOf(way))
        var ok = true
        while (ok && queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            val names = sync.local(dir)?.list()
            ok = names != null
            for (name in names.orEmpty()) {
                val p = "$dir/$name"
                val at = sync.local(p)?.toPath()
                when {
                    at == null -> ok = false
                    Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS) -> queue += p
                    Files.isRegularFile(at, LinkOption.NOFOLLOW_LINKS) -> found += p
                    else -> ok = false
                }
            }
        }
        return if (ok) found else null
    }

    private fun hashOf(path: String): String? = sync.local(path)?.let { f -> runCatching { sync.open(f).use(RemoteSync::sha256) }.getOrNull() }

    /**
     * [waiting] stay on the machine. Entries under a phone folder in the way are forgotten, so a sync back never deletes
     * the phone's files for the machine's file, and a sync up blocks them as a file is in the way there.
     */
    private fun block(way: String, waiting: List<String>) {
        blocked += waiting
        if (sync.local(way)?.isDirectory == true) for (p in files.keys.filter { it.startsWith("$way/") }) forget(p)
    }

    private fun forget(path: String) {
        files.remove(path)
        journal.forgotten(path)
    }
}

/** Deletes on the phone for a [SyncDown], through its `apply` (so to the trash), journaled first. */
internal class PhoneDeletes(
    private val sync: RemoteSync,
    private val journal: SyncJournal,
    private val apply: (path: String, target: File, downloaded: File?, kind: PulledChange.Kind) -> Unit,
    private val pulled: MutableList<PulledChange>,
    private val swapped: MutableList<String>,
) {
    /** Deletes [local] (at [path]) when it is a file with [hash], hashed again right before; whether it did. */
    fun delete(path: String, local: File, hash: String): Boolean {
        val before = PhoneStamps.of(local)
        val same = local.isFile && sync.checked(path, swapped) { sync.open(local).use(RemoteSync::sha256) } == hash
        val done = same && applied(path, local, before, hash)
        if (done) pulled += PulledChange(path, PulledChange.Kind.DELETED)
        return done
    }

    /** False, with nothing deleted, when the file was edited since [before]. */
    private fun applied(path: String, local: File, before: PhoneStamps, hash: String): Boolean {
        journal.intents(mapOf(path to SyncState.Pending(SyncState.Pending.Kind.DELETE_LOCAL, hash)), durable = false)
        sync.compared.set(local, before)
        return try {
            apply(path, local, null, PulledChange.Kind.DELETED)
            true
        } catch (_: PhoneChangedException) {
            journal.settled(path)
            false
        }
    }
}
