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
 * - Names that differ only in case ([SyncCase]), and a file that became a folder or the other way round ([SyncKinds]),
 *   are sorted out around the uploads; a file that can't be synced for either reason is named in [SyncReport.blocked].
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

        /** A folder is there now: neither side's is replaced. */
        data object Blocked : OnMachine
    }

    private val files = state.files.toMutableMap()
    private val refused = mutableListOf<String>()
    private val swapped: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val kept = mutableListOf<String>()
    private val both = mutableListOf<String>()
    private val blocked = mutableListOf<String>()
    private var secretFiles = 0
    private val deletes = SyncDeletes(sync, journal, files, scan)
    private val case = SyncCase(sync, journal, files, scan)
    private val kinds = SyncKinds(sync, files, scan, deletes)

    suspend fun run(onProgress: (done: Int, total: Int) -> Unit): Pair<SyncState, SyncReport> {
        case.renames()
        val changed = changedOnPhone(case.blockAliases())
        val plans = plan(changed)
        val upload = SyncUpload(sync, journal, swapped)
        val sent = mutableListOf<SyncUpload.Plan>()
        for ((i, round) in case.rounds(kinds.fileToFolder(withoutSecrets(plans))).withIndex()) {
            val go = if (i == 0) round else case.recheck(round)
            sent += go
            upload.send(go, plans.size, onProgress)
        }
        files.putAll(upload.done)
        for (send in sent.filter { it.path in upload.changed }) {
            if (send.known) both += send.path else kept += send.path
        }
        onProgress(plans.size, plans.size)
        deleteRemoved()
        // Uploads with no outcome (a child cancelled on its own) stay pending, for the next sync to settle.
        val outcomes = upload.done.keys + upload.changed + upload.secret + swapped + upload.blocked
        val unsettled = sent.filter { it.path !in outcomes }
        return state.copy(files = files, pending = unsettled.associate { it.path to it.intent }) to SyncReport(
            uploaded = upload.done.size, removedRemote = deletes.removed, skippedSecrets = secretFiles + upload.secret.size + scan.secrets.size,
            refused = (refused + swapped).distinct(), swapped = swapped.distinct(), keptOnMachine = kept, changedOnBoth = both,
            blocked = (case.blocked + kinds.blocked + blocked + upload.blocked).distinct(),
        )
    }

    /**
     * The phone's files whose content isn't the agreed one, but for [blocked] ones. One only touched gets its new stamps
     * and isn't hashed again.
     */
    private fun changedOnPhone(blocked: Set<String>): List<Change> = scan.files.filterKeys { it !in blocked }.mapNotNull { (path, local) ->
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
        // A folder there may be one the phone turned into this file ([SyncKinds.folderToFile]).
        val onMachine = onMachine(unknown.map { it.path })
        val plans = mutableMapOf<String, SyncUpload.Plan>()
        for (c in unknown) {
            val found = onMachine[c.path]
            when {
                found == null || (found.folder && kinds.folderToFile(c.path)) -> plans[c.path] = SyncUpload.Plan(c, Expected.Nothing, known = false)
                !found.folder -> kept += c.path
            }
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
                OnMachine.Blocked -> blocked += c.path
            }
        }
        return plans
    }

    private suspend fun onMachine(c: Change, known: SyncState.Synced): OnMachine {
        val remote = sync.remote(c.path)
        val stat = sync.fs.stat(remote)
        val unchanged = stat != null && stat.size == known.remoteSize && stat.mtime == known.remoteMtime
        // Hashed only when its size could make it the agreed content or the phone's new one.
        val sizeFits = stat != null && !stat.folder && (stat.size == known.remoteSize || stat.size == c.local.size)
        val hash = if (sizeFits && !unchanged) sync.fs.hashOf(remote) else null
        return when {
            stat == null -> OnMachine.Upload(Expected.Nothing)
            stat.folder -> OnMachine.Blocked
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
     * What the machine already has at each of [paths], by path. A few are looked up one by one; more take one scan, and
     * what the scan leaves out (files over [RemoteSync.MAX_FILE], folders, links and other kinds, rule-skipped names)
     * is looked up one by one too, so both agree. A lookup that fails (anything but "no such file") throws: the sync
     * stops rather than upload over a file it couldn't see.
     */
    private suspend fun onMachine(paths: List<String>): Map<String, RemoteStat> {
        suspend fun exist(some: List<String>): Map<String, RemoteStat> {
            val found = ConcurrentHashMap<String, RemoteStat>()
            SftpTransfer.forEachConcurrent(some, SftpTransfer.PARALLEL_REQUESTS) { path ->
                sync.fs.stat(sync.remote(path))?.let { found[path] = it }
            }
            return found
        }
        return when {
            paths.isEmpty() -> emptyMap()
            paths.size <= RemoteSync.STAT_ONE_BY_ONE -> exist(paths)
            else -> {
                // No folder on the machine yet (null): nothing is there.
                val listed = sync.scanRemote().files
                val wanted = paths.toSet()
                if (listed == null) emptyMap() else listed.filterKeys { it in wanted } + exist(paths.filter { it !in listed })
            }
        }
    }

    /**
     * Deleted on the phone: delete the machine's copy, unless it changed there since (then it comes back down)
     * ([SyncDeletes]). Not one a name in another case or a blocked file stands for on the machine ([SyncCase.spared]),
     * nor one in a folder a blocked phone file would replace ([SyncKinds.spared]).
     */
    private suspend fun deleteRemoved() {
        val known = files.keys.filter { it !in kinds.spared }
        val spared = case.spared(known)
        deletes.delete(known.filter { it !in spared })
    }
}
