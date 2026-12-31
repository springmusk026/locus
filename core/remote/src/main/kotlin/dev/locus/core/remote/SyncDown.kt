package dev.locus.core.data.remote

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * One [RemoteSync.down] from a settled [state]: what changed on the machine since is brought to the phone through
 * [apply]. Downloads finish before any change is applied. Each change on the phone is journaled right before it is
 * made (with the phone's file as it was, and whether it is a conflict) and agreed right after. A file changed on both
 * sides is reported to [onConflict] after its copy is in the trash and before it is agreed; a sync cut off between
 * the two is told by the next one's settle ([SyncSettle]).
 */
internal class SyncDown(
    private val sync: RemoteSync,
    private val journal: SyncJournal,
    private val onConflict: (String) -> Unit,
    private val state: SyncState,
    private val apply: (path: String, target: File, downloaded: File?, kind: PulledChange.Kind) -> Unit,
) {
    /** A changed file from the machine, downloaded to [tmp], with its [hash]. */
    private class Fetched(val path: String, val stat: RemoteStat, val tmp: File, val hash: String)

    private val files = state.files.toMutableMap()
    private val pulled = mutableListOf<PulledChange>()
    private val conflicts = mutableListOf<String>()
    private val refused = mutableListOf<String>()
    private val swapped = mutableListOf<String>()
    private val deletedThere = mutableListOf<String>()
    private val recheck = SyncRecheck(sync, files)
    private val phone = PhoneDeletes(sync, journal, apply, pulled, swapped)
    private val kinds = SyncDownKinds(sync, journal, files, phone)

    suspend fun run(): Pair<SyncState, SyncReport> {
        val scan = sync.scanRemote()
        // No folder on the machine: nothing is agreed any more, and nothing is pending.
        val remote = scan.files ?: return state.copy(files = emptyMap(), pending = emptyMap()) to SyncReport()
        refused += scan.refused
        // This sync's own folder: another project syncing at the same time has its own.
        val session = sync.newSession()
        try {
            recheck.run(remote)
            val changed = remote.filter { (path, stat) -> wanted(path, stat) }
            val fetched = download(changed.keys.toList(), session)
            // All downloaded: now what is in the way on the phone (a file for a folder, or the other way round) goes.
            kinds.clearWay()
            for ((path, stat) in changed) {
                val tmp = fetched.getValue(path)
                try {
                    if (path !in kinds.blocked) pull(Fetched(path, stat, tmp, RemoteSync.sha256(tmp)))
                } finally {
                    tmp.delete()
                }
            }
            deleteGone(remote)
        } finally {
            session.deleteRecursively()
        }
        val report = SyncReport(
            pulled = pulled, conflicts = conflicts, refused = (refused + swapped).distinct(), swapped = swapped.distinct(), blocked = kinds.blocked.toList(),
            deletedThere = deletedThere, leftovers = scan.leftovers,
        )
        return state.copy(files = files, pending = emptyMap()) to report
    }

    /** Whether [path] changed on the machine since it was agreed, and may be written on the phone ([SyncDownKinds.allows]). */
    private fun wanted(path: String, stat: RemoteStat): Boolean {
        val known = files[path]
        if (known?.hasStamps(stat) == true) return false
        val allowed = kinds.allows(path)
        if (allowed == null) refused += path
        return allowed == true
    }

    /** Downloaded several at once, into this sync's own folder; then checked and applied one by one. */
    private suspend fun download(paths: List<String>, session: File): Map<String, File> {
        val fetched = ConcurrentHashMap<String, File>()
        SftpTransfer.forEachConcurrent(paths, RemoteSync.PARALLEL_FILES) { path ->
            val tmp = File.createTempFile("pull", ".part", session)
            tmp.outputStream().buffered(RemoteSync.DOWNLOAD_BUFFER).use { out -> sync.fs.download(sync.remote(path), out, RemoteSync.MAX_FILE) }
            fetched[path] = tmp
        }
        return fetched
    }

    private fun pull(f: Fetched) {
        val known = files[f.path]
        // Checked again after the download, right before the phone's copy is read or replaced.
        val local = if (known?.hash == f.hash) null else sync.local(f.path)
        when {
            known != null && known.hash == f.hash -> files[f.path] = known.copy(remoteSize = f.stat.size, remoteMtime = f.stat.mtime, unsure = recheck.unsure(f.stat))
            local == null -> refused += f.path
            else -> pullTo(f, local, known)
        }
    }

    /**
     * Compares the phone's copy and replaces it, unless it was edited in between: then it is compared again, so what goes
     * to the trash is what was compared and an edit made during the sync is named as a conflict. One that never stops
     * changing is replaced as a conflict.
     */
    private fun pullTo(f: Fetched, local: File, known: SyncState.Synced?) {
        var placed = false
        var looks = 0
        while (!placed) {
            val last = ++looks == MAX_LOOKS
            val before = PhoneStamps.of(local)
            val localHash = if (local.isFile) sync.checked(f.path, swapped) { sync.open(local).use(RemoteSync::sha256) } else null
            placed = when {
                // Read through a folder swapped for a link: neither compared nor replaced.
                local.isFile && localHash == null -> true
                localHash == f.hash -> {
                    agree(f.path, SyncState.Synced(f.hash, before.size, sync.phoneMtime(before.mtime), f.stat.size, f.stat.mtime, recheck.unsure(f.stat)))
                    true
                }
                // The phone has other content than agreed, or than nothing agreed (a file the state doesn't know).
                else -> replace(f, local, before, conflict = localHash != null && (last || localHash != known?.hash), last)
            }
        }
    }

    /** Whether the phone's file was replaced: false, with nothing changed, when it isn't as it was at [before] any more, unless [anyway]. */
    private fun replace(f: Fetched, local: File, before: PhoneStamps, conflict: Boolean, anyway: Boolean): Boolean {
        val kind = if (before.existed) PulledChange.Kind.CHANGED else PulledChange.Kind.CREATED
        val intent = SyncState.Pending(
            SyncState.Pending.Kind.PULL, f.hash, before.size, before.mtime,
            f.stat.size, f.stat.mtime, existed = before.existed, conflict = conflict,
        )
        journal.intents(mapOf(f.path to intent), durable = false)
        if (!applied(f, local, before.takeUnless { anyway }, kind)) {
            journal.settled(f.path)
            return false
        }
        if (f.stat.executable && local.isFile) local.setExecutable(true, false)
        if (conflict) {
            // The phone's copy is in the trash now; told before it is agreed, so a cut here is told by the next settle.
            onConflict(f.path)
            conflicts += f.path
        }
        // Hashed again at the next up: an edit made right after the write would otherwise be agreed as what was written.
        agree(f.path, SyncState.Synced(f.hash, local.length(), RemoteSync.REHASH, f.stat.size, f.stat.mtime, recheck.unsure(f.stat)))
        pulled += PulledChange(f.path, kind)
        return true
    }

    /** Has [f] put in place, unless the phone's file isn't as it was at [before] (null: whatever it is): then false. */
    private fun applied(f: Fetched, local: File, before: PhoneStamps?, kind: PulledChange.Kind): Boolean {
        sync.compared.set(local, before)
        return try {
            sync.compared.check(local)
            apply(f.path, local, f.tmp, kind)
            true
        } catch (_: PhoneChangedException) {
            false
        }
    }

    private companion object {
        /** Times a file that keeps changing on the phone is compared before it is replaced. */
        const val MAX_LOOKS = 5
    }

    /**
     * Deleted on the machine: delete on the phone too, unless the phone's copy changed since. Missing from the scan
     * isn't enough: one the rules skip now (a new `.locusignore` line, a folder included), one over the size limit or a
     * link is left out of it too, so those, and any file a stat still finds there, keep their entry and the phone's file.
     * A folder there now counts as the file gone. So does a file the machine renamed in case only, on a disk that ignores
     * case ([DownNames]); the phone's goes only when it is another file than the one just pulled under the new name.
     */
    private suspend fun deleteGone(remote: Map<String, RemoteStat>) {
        val names = DownNames(sync, remote.keys, files)
        for ((path, known) in files.filterKeys { it !in remote }) {
            val local = sync.local(path)
            val gone = if (local == null) null else goneFromMachine(path, names)
            when {
                local == null -> {
                    // Under a file the phone has now where a folder was: gone on both sides, nothing to name.
                    if (kinds.fileAbove(path) == null) refused += path
                    forget(path)
                }
                gone == null -> Unit
                else -> {
                    if (gone && !phone.delete(path, local, known.hash) && local.exists()) deletedThere += path
                    forget(path)
                }
            }
        }
    }

    /**
     * Null when known [path] may still be on the machine (a rule skips it, or a stat finds a file); otherwise whether
     * the phone's copy may go too: not when it is the file just pulled under a name in another case.
     */
    private suspend fun goneFromMachine(path: String, names: DownNames): Boolean? {
        if (sync.rules.skipsAny(path)) return null
        val twin = names.renamedTo(path)
        return when {
            twin != null -> PhoneNames.spelled(sync, path) && PhoneNames.spelled(sync, twin)
            sync.fs.stat(sync.remote(path))?.folder != false -> true
            else -> null
        }
    }

    private fun forget(path: String) {
        files.remove(path)
        journal.forgotten(path)
    }

    private fun agree(path: String, synced: SyncState.Synced) {
        files[path] = synced
        journal.agreed(path, synced)
    }
}

/** Whether the rules skip [path] (a file) or any folder it is in: [SyncRules.skip] looks at one name only. */
internal fun SyncRules.skipsAny(path: String): Boolean {
    val parts = path.split('/')
    return skip(path, false) != null || (1 until parts.size).any { skip(parts.take(it).joinToString("/"), true) != null }
}
