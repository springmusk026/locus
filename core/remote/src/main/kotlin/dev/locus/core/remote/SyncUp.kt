package dev.locus.core.data.remote

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * One [RemoteSync.up] from a settled [state]: what changed on the phone since is uploaded, and what was deleted there
 * is deleted on the machine, but never over or instead of a file that changed on the machine meanwhile.
 *
 * - A path the state doesn't know is uploaded only when the machine has nothing there (#741), in any case (#870;
 *   [SyncLookup]).
 * - A known path is uploaded only over the file the state agreed on: one only touched there (same hash) counts as
 *   that; one with other content is left, and named in [SyncReport.changedOnBoth]; one with the phone's new content
 *   just becomes agreed. Where the stamps can't vouch for the file, its content is compared ([SyncRecheck]).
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

        /** Changed there too; [read]: found by its content, which its stamps may not show. */
        data class Changed(val read: Boolean) : OnMachine

        /** A folder is there now: neither side's is replaced. */
        data object Blocked : OnMachine
    }

    private val files = state.files.toMutableMap()
    private val refused = mutableListOf<String>()
    private val swapped: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val kept = mutableListOf<String>()
    private val both = mutableListOf<String>()
    private val blocked = mutableListOf<String>()
    private val deletedThere = mutableListOf<String>()
    private var secretFiles = 0
    private val deletes = SyncDeletes(sync, journal, files, scan)
    private val case = SyncCase(sync, journal, files, scan)
    private val kinds = SyncKinds(sync, files, scan, deletes)

    suspend fun run(onProgress: (done: Int, total: Int) -> Unit): Pair<SyncState, SyncReport> {
        case.renames()
        val changed = changedOnPhone(case.blockAliases(kinds))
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
            deletedHere = deletes.changed.toList(), deletedThere = deletedThere,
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
            val mtime = sync.phoneMtime(local.mtime)
            if (known.mtime != mtime) files[path] = known.copy(mtime = mtime, size = local.size)
            null
        } else {
            Change(path, local.copy(mtime = sync.phoneMtime(local.mtime)), hash)
        }
    }

    /** Which changes go up and over what, in scan order. */
    private suspend fun plan(changed: List<Change>): List<SyncUpload.Plan> {
        val (unknown, known) = changed.partition { files[it.path] == null }
        // A file the state doesn't know is never uploaded over one the machine already has (a state dropped by a
        // restore, a first link to a folder with files in it), nor into a folder it spells in another case.
        // A folder there may be one the phone turned into this file ([SyncKinds.folderToFile]).
        val vouched = if (unknown.isEmpty()) emptySet() else RemoteNames.folders(files.keys.filter { it in scan.files })
        val found = SyncLookup(sync, vouched).look(unknown.map { it.path })
        val plans = mutableMapOf<String, SyncUpload.Plan>()
        for (c in unknown) {
            val there = found.files[c.path]
            val alias = found.aliases[c.path]
            val free = if (there == null) alias == null else there.folder && kinds.folderToFile(c.path, alias?.actual ?: c.path)
            when {
                free -> plans[c.path] = SyncUpload.Plan(c, Expected.Nothing, known = false)
                alias != null -> case.block(c.path, alias)
                there?.folder == false -> kept += c.path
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
                is OnMachine.Upload -> {
                    if (m.expected == Expected.Nothing) deletedThere += c.path
                    plans[c.path] = SyncUpload.Plan(c, m.expected, known = true)
                }
                is OnMachine.Touched -> {
                    files[c.path] = known.copy(remoteSize = m.stat.size, remoteMtime = m.stat.mtime, unsure = true)
                    plans[c.path] = SyncUpload.Plan(c, Expected.Stat(m.stat.size, m.stat.mtime), known = true)
                }
                is OnMachine.Same -> {
                    val synced = SyncState.Synced(c.hash, c.local.size, c.local.mtime, m.stat.size, m.stat.mtime, unsure = true)
                    files[c.path] = synced
                    journal.agreed(c.path, synced)
                }
                is OnMachine.Changed -> {
                    both += c.path
                    if (m.read) files[c.path] = known.edited()
                }
                OnMachine.Blocked -> blocked += c.path
            }
        }
        return plans
    }

    private suspend fun onMachine(c: Change, known: SyncState.Synced): OnMachine {
        val remote = sync.remote(c.path)
        val stat = sync.fs.stat(remote)
        val unchanged = stat != null && known.hasStamps(stat) && !known.unsure
        val hash = if (stat == null || unchanged) null else hashThere(c, known, stat)
        return when {
            stat == null -> OnMachine.Upload(Expected.Nothing)
            stat.folder -> OnMachine.Blocked
            unchanged -> OnMachine.Upload(Expected.Stat(stat.size, stat.mtime))
            hash == known.hash -> OnMachine.Touched(stat)
            hash == c.hash -> OnMachine.Same(stat)
            else -> OnMachine.Changed(read = hash != null)
        }
    }

    /** The machine's content, read only when its size could make it the agreed content or the phone's new one. */
    private suspend fun hashThere(c: Change, known: SyncState.Synced, stat: RemoteStat): String? {
        val remote = sync.remote(c.path)
        return when {
            stat.folder || (stat.size != known.remoteSize && stat.size != c.local.size) -> null
            // Only checked as its stamps can't vouch for it: one that can't be read is left, not overwritten.
            known.hasStamps(stat) -> sync.fs.hashOrNull(remote)
            else -> sync.fs.hashOf(remote)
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
