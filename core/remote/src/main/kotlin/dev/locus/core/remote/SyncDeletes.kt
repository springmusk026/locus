package dev.locus.core.data.remote

/**
 * Deletes on the machine the copies of known files deleted on the phone, for [SyncUp]: unless one changed there since
 * (then it comes back down), or a rule leaves it out now. Each is journaled first, looked at again right before its
 * remove, and forgotten only once a second look finds it gone: a remove can fail without saying so. A folder where the
 * file was counts as the file gone, and is never removed as one.
 */
internal class SyncDeletes(
    private val sync: RemoteSync,
    private val journal: SyncJournal,
    private val files: MutableMap<String, SyncState.Synced>,
    private val scan: LocalScan,
) {
    private enum class Gone { LEAVE, ALREADY, DELETE }

    /** Files left there as they changed on the machine since the last sync. */
    val changed = linkedSetOf<String>()

    /** Files deleted on the machine, or found gone there, so far. */
    var removed = 0
        private set

    /** Deletes what it may of known [paths]; returns those no longer known (deleted, or already gone). */
    suspend fun delete(paths: Collection<String>): Set<String> {
        val done = mutableSetOf<String>()
        val doomed = mutableListOf<String>()
        for (path in paths) {
            when (deletable(path)) {
                Gone.LEAVE -> Unit
                Gone.ALREADY -> {
                    forget(path)
                    removed++
                    done += path
                }
                Gone.DELETE -> doomed += path
            }
        }
        val intent = { path: String -> SyncState.Pending(SyncState.Pending.Kind.DELETE_REMOTE, files.getValue(path).hash) }
        journal.intents(doomed.associateWith(intent), durable = true)
        for (path in doomed) if (removeOne(path)) done += path
        return done
    }

    /** Looked at again right before: a file changed there since the first look stays, and so does its entry. */
    private suspend fun removeOne(path: String): Boolean {
        val known = files.getValue(path)
        val gone = sync.fs.remove(sync.remote(path), Expected.Stat(known.remoteSize, known.remoteMtime))
        if (gone) {
            forget(path)
            removed++
        } else {
            if (fileAt(path)?.let(known::hasStamps) == false) changed += path
            journal.settled(path)
        }
        return gone
    }

    /** Whether the machine's copy of known [path] is to be deleted, is already gone, or stays. */
    private suspend fun deletable(path: String): Gone {
        // A name an older version agreed on without checking: forgotten rather than delete "$remoteRoot/../…".
        val safe = RemoteSync.isSafeRelative(path)
        if (!safe) forget(path)
        // Never deleted on the machine because a rule (a folder's, too) leaves it out now.
        val skip = !safe || path in scan.files || sync.rules.skipsAny(path) || path in scan.tooLarge
        val known = files[path]
        val remote = if (skip || known == null) null else fileAt(path)
        return when {
            skip || known == null -> Gone.LEAVE
            remote == null -> Gone.ALREADY
            sync.sameThere(path, known, remote) -> Gone.DELETE
            // Its stamps can't vouch for it and it can't be read: never deleted unseen, and tried again at the next sync.
            known.hasStamps(remote) && sync.fs.hashOrNull(sync.remote(path)) == null -> Gone.LEAVE
            else -> {
                changed += path
                // Marked, as its stamps may not show the edit: the sync back brings it.
                files[path] = known.edited()
                Gone.LEAVE
            }
        }
    }

    /** The machine's file at [path]; a folder there is no file. */
    private suspend fun fileAt(path: String): RemoteStat? = sync.fs.stat(sync.remote(path))?.takeUnless { it.folder }

    private fun forget(path: String) {
        files.remove(path)
        journal.forgotten(path)
    }
}
