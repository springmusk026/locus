package dev.locus.core.data.remote

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * One [RemoteSync.up] from a settled [state]: what changed on the phone since is uploaded, and what was deleted there
 * is deleted on the machine, but never over or instead of a file that changed on the machine meanwhile.
 *
 * - A path the state doesn't know is uploaded only when the machine has nothing there (#741).
 * - A known path is uploaded only over the file the state agreed on: one only touched there (same hash) counts as
 *   that; one with other content is left, and named in [SyncReport.changedOnBoth]; one with the phone's new content
 *   just becomes agreed.
 * - Every upload and delete on the machine is journaled first ([SyncJournal.intents], on disk), and each one done
 *   right after, so a sync cut off anywhere is settled by the next ([SyncSettle]).
 */
internal class SyncUp(
    private val sync: RemoteSync,
    private val journal: SyncJournal,
    private val state: SyncState,
    private val scan: LocalScan,
) {
    /** A file whose content on the phone isn't the agreed one. */
    class Change(val path: String, val local: LocalFile, val hash: String)

    /** What one stat (and maybe a hash) of the machine's copy of a known [Change] found. */
    private sealed interface OnMachine {
        /** Upload it, over [expected]. */
        data class Upload(val expected: Expected) : OnMachine

        /** Only touched there: the agreed content with new stamps. */
        data class Touched(val stat: RemoteStat) : OnMachine

        /** Already the phone's new content. */
        data class Same(val stat: RemoteStat) : OnMachine

        /** Changed there too. */
        data object Changed : OnMachine
    }

    private val files = state.files.toMutableMap()
    private val refused = mutableListOf<String>()
    private val swapped: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val kept = mutableListOf<String>()
    private val both = mutableListOf<String>()
    private var secretFiles = 0

    suspend fun run(onProgress: (done: Int, total: Int) -> Unit): Pair<SyncState, SyncReport> {
        val changed = changedOnPhone()
        val plans = plan(changed)
        val sends = withoutSecrets(plans)
        val upload = SyncUpload(sync, journal, swapped)
        upload.send(sends, plans.size, onProgress)
        files.putAll(upload.done)
        for (send in sends.filter { it.path in upload.changed }) {
            if (send.known) both += send.path else kept += send.path
        }
        onProgress(plans.size, plans.size)
        val removed = deleteRemoved()
        // Uploads with no outcome (a child cancelled on its own) stay pending, for the next sync to settle.
        val unsettled = sends.filter { it.path !in upload.done && it.path !in upload.changed && it.path !in upload.secret && it.path !in swapped }
        return state.copy(files = files, pending = unsettled.associate { it.path to it.intent }) to SyncReport(
            uploaded = upload.done.size, removedRemote = removed, skippedSecrets = secretFiles + upload.secret.size + scan.secrets.size,
            refused = (refused + swapped).distinct(), swapped = swapped.distinct(), keptOnMachine = kept, changedOnBoth = both,
        )
    }

    /** The phone's files whose content isn't the agreed one. One only touched gets its new stamps and isn't hashed again. */
    private fun changedOnPhone(): List<Change> = scan.files.mapNotNull { (path, local) ->
        val known = files[path]
        if (sync.local(path) == null) {
            refused += path
            return@mapNotNull null
        }
        val hash = if (known != null && known.size == local.size && known.mtime == local.mtime) known.hash
        else sync.checked(path, swapped) { sync.open(local.file).use(RemoteSync::sha256) } ?: return@mapNotNull null
        if (known != null && known.hash == hash) {
            if (known.mtime != local.mtime) files[path] = known.copy(mtime = local.mtime, size = local.size)
            null
        } else {
            Change(path, local, hash)
        }
    }

    /** Which changes go up and over what, in scan order. */
    private suspend fun plan(changed: List<Change>): List<SyncUpload.Plan> {
        val (unknown, known) = changed.partition { files[it.path] == null }
        // A file the state doesn't know is never uploaded over one the machine already has (a state dropped by a
        // restore, a first link to a folder with files in it).
        val onMachine = onMachine(unknown.map { it.path })
        val plans = mutableMapOf<String, SyncUpload.Plan>()
        for (c in unknown) {
            if (c.path in onMachine) kept += c.path else plans[c.path] = SyncUpload.Plan(c, Expected.Nothing, known = false)
        }
        plans.putAll(checkKnown(known))
        return changed.mapNotNull { plans[it.path] }
    }

    /** Looks at the machine's copy of each known change, several at once, and plans or records what it found. */
    private suspend fun checkKnown(changes: List<Change>): Map<String, SyncUpload.Plan> {
        val agreed = changes.associate { it.path to files.getValue(it.path) }
        val found = ConcurrentHashMap<String, OnMachine>()
        SftpTransfer.forEachConcurrent(changes, SftpTransfer.PARALLEL_REQUESTS) { c -> found[c.path] = onMachine(c, agreed.getValue(c.path)) }
        val plans = mutableMapOf<String, SyncUpload.Plan>()
        for (c in changes) {
            val known = agreed.getValue(c.path)
            when (val m = found.getValue(c.path)) {
                is OnMachine.Upload -> plans[c.path] = SyncUpload.Plan(c, m.expected, known = true)
                is OnMachine.Touched -> {
                    files[c.path] = known.copy(remoteSize = m.stat.size, remoteMtime = m.stat.mtime)
                    plans[c.path] = SyncUpload.Plan(c, Expected.Stat(m.stat.size, m.stat.mtime), known = true)
                }
                is OnMachine.Same -> {
                    val synced = SyncState.Synced(c.hash, c.local.size, c.local.mtime, m.stat.size, m.stat.mtime)
                    files[c.path] = synced
                    journal.agreed(c.path, synced)
                }
                OnMachine.Changed -> both += c.path
            }
        }
        return plans
    }

    private suspend fun onMachine(c: Change, known: SyncState.Synced): OnMachine {
        val remote = sync.remote(c.path)
        val stat = sync.fs.stat(remote)
        val unchanged = stat != null && stat.size == known.remoteSize && stat.mtime == known.remoteMtime
        // Hashed only when its size could make it the agreed content or the phone's new one.
        val sizeFits = stat != null && (stat.size == known.remoteSize || stat.size == c.local.size)
        val hash = if (sizeFits && !unchanged) sync.fs.hashOf(remote) else null
        return when {
            stat == null -> OnMachine.Upload(Expected.Nothing)
            unchanged -> OnMachine.Upload(Expected.Stat(stat.size, stat.mtime))
            hash == known.hash -> OnMachine.Touched(stat)
            hash == c.hash -> OnMachine.Same(stat)
            else -> OnMachine.Changed
        }
    }

    /** [plans] without files holding a vault value, checked again right before they're read: a link swapped in isn't followed. */
    private fun withoutSecrets(plans: List<SyncUpload.Plan>): List<SyncUpload.Plan> = plans.mapNotNull { p ->
        val file = sync.local(p.path)
        val secret = file?.let { f -> sync.checked(p.path, swapped) { sync.open(f).use { SyncRules.containsSecret(it, sync.secrets) } } }
        when {
            file == null -> { refused += p.path; null }
            secret == null -> null
            secret -> { secretFiles++; null }
            else -> p.copy(file = file)
        }
    }

    /**
     * Which of [paths] the machine already has something at. A few are looked up one by one; more take one scan, and
     * what the scan leaves out (files over [RemoteSync.MAX_FILE], links and other kinds, rule-skipped names) is looked
     * up one by one too, so both agree. A lookup that fails (anything but "no such file") throws: the sync stops rather
     * than upload over a file it couldn't see.
     */
    private suspend fun onMachine(paths: List<String>): Set<String> {
        suspend fun exist(some: List<String>): Set<String> {
            val found = ConcurrentHashMap.newKeySet<String>()
            SftpTransfer.forEachConcurrent(some, SftpTransfer.PARALLEL_REQUESTS) { path ->
                if (sync.fs.stat(sync.remote(path)) != null) found += path
            }
            return found
        }
        return when {
            paths.isEmpty() -> emptySet()
            paths.size <= RemoteSync.STAT_ONE_BY_ONE -> exist(paths)
            else -> {
                // No folder on the machine yet (null): nothing is there.
                val listed = sync.scanRemote().files?.keys
                if (listed == null) emptySet() else paths.filter { it in listed }.toSet() + exist(paths.filter { it !in listed })
            }
        }
    }

    /**
     * Deleted on the phone: delete the machine's copy, unless it changed there since (then it comes back down). Each
     * is journaled first, and forgotten only once a second look finds it gone: a remove can fail without saying so.
     */
    private suspend fun deleteRemoved(): Int {
        var removed = 0
        val doomed = mutableListOf<String>()
        for (path in files.keys.toList()) {
            when (deletable(path)) {
                Gone.LEAVE -> Unit
                Gone.ALREADY -> {
                    forget(path)
                    removed++
                }
                Gone.DELETE -> doomed += path
            }
        }
        val intent = { path: String -> SyncState.Pending(SyncState.Pending.Kind.DELETE_REMOTE, files.getValue(path).hash) }
        journal.intents(doomed.associateWith(intent), durable = true)
        for (path in doomed) {
            // Looked at again right before: a file changed there since the first look stays, and so does its entry.
            val known = files.getValue(path)
            val now = sync.fs.stat(sync.remote(path))
            if (now != null && (now.size != known.remoteSize || now.mtime != known.remoteMtime)) {
                journal.settled(path)
                continue
            }
            if (now != null) sync.fs.remove(sync.remote(path))
            if (now == null || sync.fs.stat(sync.remote(path)) == null) {
                forget(path)
                removed++
            } else {
                journal.settled(path)
            }
        }
        return removed
    }

    private enum class Gone { LEAVE, ALREADY, DELETE }

    /** Whether the machine's copy of known [path] is to be deleted, is already gone, or stays. */
    private suspend fun deletable(path: String): Gone {
        // A name an older version agreed on without checking: forgotten rather than delete "$remoteRoot/../…".
        val safe = RemoteSync.isSafeRelative(path)
        if (!safe) forget(path)
        // Never deleted on the machine because a rule (a folder's, too) leaves it out now.
        val skip = !safe || path in scan.files || sync.rules.skipsAny(path) || path in scan.tooLarge
        val known = files[path]
        val remote = if (skip || known == null) null else sync.fs.stat(sync.remote(path))
        return when {
            skip || known == null -> Gone.LEAVE
            remote == null -> Gone.ALREADY
            remote.size == known.remoteSize && remote.mtime == known.remoteMtime -> Gone.DELETE
            else -> Gone.LEAVE
        }
    }

    private fun forget(path: String) {
        files.remove(path)
        journal.forgotten(path)
    }
}
