package dev.locus.core.data.repository

import dev.locus.core.agent.tools.ChangeRecorder
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.FileReads
import dev.locus.core.agent.tools.FolderNotConnectedException
import dev.locus.core.agent.tools.LeftState
import dev.locus.core.agent.tools.LineDiff
import dev.locus.core.agent.tools.RestoreIncompleteException
import dev.locus.core.agent.tools.ShellSnapshots
import dev.locus.core.agent.tools.StoredItem
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.database.FileChangeDao
import dev.locus.core.database.FileChangeEntity
import dev.locus.core.data.agent.UndoNotes
import dev.locus.core.data.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** One path a turn changed, as the changes card shows it. */
data class TrackedChange(
    /** The row's id, for [ChangeRepository.undo]. */
    val id: Long,
    val turnId: String,
    val path: String,
    val kind: Kind,
    val added: Int,
    val removed: Int,
    /** Unified diff; null for folders, binary files and diffs too large to keep. */
    val diff: String?,
    val binary: Boolean,
    val isDirectory: Boolean,
    val undone: Boolean,
    /** Whether the state before the turn can still be put back (its trash copy is still there). */
    val canUndo: Boolean,
    /** When the turn last changed it. */
    val updatedAt: Long = 0,
    /**
     * The turn's changes to this path one by one, oldest first ([ChangeHistory]); empty when no per-edit
     * history was kept (recorded before it existed, or restored from a backup).
     */
    val edits: List<FileEdit> = emptyList(),
    /** A shell command changed it in this turn (docs/design/shell-snapshots.md), not only the file tools. */
    val byCommand: Boolean = false,
    /** Its state before the turn is in a command snapshot, not the workspace trash (what [canUndo] false then means). */
    val beforeInSnapshot: Boolean = false,
    /** The call and tool that changed it last: what a receipt goes by when no [edits] were kept. */
    val callId: String = "",
    val toolName: String = "",
    /** When the user undid it; null while it stands. */
    val undoneAt: Long? = null,
) {
    enum class Kind { CREATED, MODIFIED, DELETED }

    /** How many times a tool changed it in this turn (changes found between tool edits aren't counted). */
    val editCount: Int get() = edits.count { !it.outside }
}

/** What undoing a change would do, asked before the user confirms. */
data class UndoCheck(
    /** The file is no longer as the agent left it (the user, a command or a later turn changed it). */
    val changedSince: Boolean,
    /** Why it can't be undone, or null when it can. */
    val blocked: UndoBlock? = null,
    /** The connected folder's name, for [UndoBlock.FOLDER_GONE] and [UndoBlock.FOLDER_TAKEN]. */
    val folder: String? = null,
)

/** Why a change can't be undone; the screens say it in the user's language. */
enum class UndoBlock {
    /** Its record is gone (the chat keeps its latest turns). */
    NOT_TRACKED,

    /** Already undone, or nothing in the turn still stands. */
    NOTHING_LEFT,

    /** The earlier version is no longer in the workspace trash (it was restored or emptied). */
    TRASH_GONE,

    /** The earlier version was in a command snapshot that is no longer kept (expired, or cleared in Settings → Storage). */
    SNAPSHOT_GONE,

    /** What's at the path now can't be read, or the path goes through a link: left as it is. */
    UNREADABLE,

    /** It was in a connected folder ([UndoCheck.folder]) that isn't connected now: connecting it again brings undo back. */
    FOLDER_GONE,

    /** The same, but the folder connected under that name now isn't known to be the one the change was made in. */
    FOLDER_TAKEN,
}

/**
 * What an undo did: the paths put back ([restored]), the ones that couldn't be and are as they were ([failed]), and the
 * ones that changed without going back whole ([incomplete]). One failing never stops the others.
 */
data class UndoOutcome(
    val restored: List<String> = emptyList(),
    val failed: List<String> = emptyList(),
    /** Missing, cut short or at a version in between; the versions they had are in the workspace trash. */
    val incomplete: List<String> = emptyList(),
) {
    /** Every path went back. */
    val whole: Boolean get() = failed.isEmpty() && incomplete.isEmpty()
}

/**
 * Undos that left something, by chat, until the chat's screen says so. They outlive the screen: an undo goes on when the
 * user leaves, and what it left is said when they are back.
 */
class UndoReports {
    private val byChat = ConcurrentHashMap<String, Channel<UndoOutcome>>()

    fun of(conversationId: String): Channel<UndoOutcome> = byChat.getOrPut(conversationId) { Channel(Channel.CONFLATED) }
}

/**
 * A path a rewind (docs/design/rewind.md) would put back as it was before the later turns, or why it won't.
 * [kind] is what the later turns did to it overall: created it (it goes to the trash), deleted it (it comes
 * back) or changed it.
 */
data class RewindFile(
    val path: String,
    val kind: TrackedChange.Kind,
    val state: State,
    val isDirectory: Boolean = false,
    /** A shell command changed it after the point (docs/design/shell-snapshots.md): its change goes back too. */
    val byCommand: Boolean = false,
) {
    enum class State {
        /** It goes back as it was. */
        RESTORE,

        /** It changed since the agent left it (the user, a command, another app): left as it is, never overwritten. */
        CHANGED_SINCE,

        /** Its earlier version is no longer in the workspace trash (restored or emptied). */
        GONE,

        /** What's there can't be read or replaced ([UndoBlock.UNREADABLE]): left as it is. */
        BLOCKED,

        /** Its connected folder isn't connected now ([UndoBlock.FOLDER_GONE], [UndoBlock.FOLDER_TAKEN]): left as it is. */
        FOLDER_GONE,
    }
}

/**
 * What a rewind did to the files: [restored] paths, the ones it left as they are ([skipped]), and the ones that changed
 * without going back whole ([incomplete], as in [UndoOutcome]).
 */
data class RewindOutcome(val restored: List<String>, val skipped: List<RewindFile>, val incomplete: List<String> = emptyList())

/**
 * Tracks the workspace changes agent tools make, per chat and per turn, and undoes them. The state
 * before a change is the workspace trash's own copy (every changing tool already keeps one), or, for a
 * shell command's change, the blob in the command's snapshot ([ShellSnapshots]), so only the diff text
 * is stored here. See docs/design/change-tracking.md and docs/design/shell-snapshots.md.
 *
 * Storage is capped: each chat keeps its latest [MAX_TURNS_PER_CHAT] turns with changes, and all chats
 * together at most [MAX_DIFF_CHARS] characters of diff text; older turns are dropped first. Dropping a
 * record leaves the trash copies alone: they're the user's, in Workspace → Trash.
 */
@Singleton
class ChangeRepository @Inject constructor(
    private val dao: FileChangeDao,
    private val workspace: Workspace,
    private val reads: FileReads,
    @param:IoDispatcher private val io: CoroutineDispatcher,
    /** Per-edit history beside the table (no schema change); a store without a folder keeps none. */
    private val history: ChangeHistory = ChangeHistory(null),
    /**
     * Command snapshots (docs/design/shell-snapshots.md): where the "before" of a file a shell command changed
     * is kept. Null where there are none (tests of the file tools alone).
     */
    private val snapshots: ShellSnapshots? = null,
    /** Why a turn's commands weren't snapshotted, for the changes card. */
    private val notes: ShellNotes = ShellNotes(null),
) : ChangeRecorder {
    internal var clock: () -> Long = System::currentTimeMillis
    private val lock = Mutex()

    /** Undos the user hasn't been told about yet ([UndoOutcome.whole] false, or nothing ran). */
    val undoReports = UndoReports()

    /** Files the user undid that a chat's agent, Locus's or a coding agent, hasn't been told about yet. */
    val undoNotes = UndoNotes()

    /**
     * Diff text kept across all chats, kept up to date as rows change so recording doesn't sum the whole table
     * each time; null until the first [record] sums it. Rows deleted with their chat leave it too high, never too
     * low: the next [pruneAll] then finds less to drop and sets it right. Guarded by [lock].
     */
    private var diffChars: Long? = null

    /** [diffChars] for tests. */
    internal val trackedDiffChars: Long? get() = diffChars

    /**
     * The chat's tracked changes, oldest first, each with its edit history. The database runs the query again on
     * a write to any chat; the same rows are dropped here before their histories are read again.
     */
    fun observe(conversationId: String): Flow<List<TrackedChange>> =
        dao.observe(conversationId).distinctUntilChanged().map { rows ->
            val edits = rows.map { it.turnId }.distinct().associateWith { history.forTurn(it).groupBy { e -> e.path } }
            rows.map { it.toTracked(edits[it.turnId]?.get(it.path).orEmpty()) }
        }.flowOn(io)

    /** The chat's notes about commands whose changes weren't tracked, by turn id. */
    fun observeNotes(conversationId: String): Flow<Map<String, List<ShellNote>>> = notes.observe(conversationId)

    /**
     * A change's kept "before": a file tool's trash entry, or a command snapshot's blob ([ShellSnapshots.ref]).
     * Null once it's gone (the trash entry restored or emptied, the snapshot expired or cleared).
     */
    private fun beforePayload(ref: String?): File? {
        if (ref == null) return null
        ShellSnapshots.parseRef(ref)?.let { (hash, _) -> return snapshots?.blob(hash) }
        return workspace.trashPayload(ref)
    }

    /**
     * Adds this call's change of [change]'s path to the turn's edit history: first a change found in
     * between, when the file wasn't as the previous edit left it, then the edit itself with its own diff
     * (this call's trash copy against what the agent left, [After]).
     */
    private fun recordEdit(change: FileChange, after: After, isDirectory: Boolean, now: Long) {
        val turnId = change.owner.turnId
        val before = if (change.existedBefore) beforePayload(change.beforeTrashId) else null
        var edits = history.forTurn(turnId)
        val previous = edits.lastOrNull { it.path == change.path && !it.outside }
        if (previous != null && !isDirectory) {
            // What the file was just before this call: its trash copy, or nothing.
            val beforeSha = when {
                !change.existedBefore -> null
                before != null && before.isFile -> sha256(before)
                else -> previous.afterSha256 // unknown: don't claim an outside change
            }
            if (beforeSha != previous.afterSha256) {
                edits = history.append(turnId, FileEdit(change.path, "", OUTSIDE_TOOL, (now - 1).coerceAtLeast(previous.at), outside = true), edits)
            }
        }
        val diff = if (isDirectory) {
            null
        } else {
            val beforeText = if (change.existedBefore) before?.takeIf { it.isFile }?.let { textOf(it) ?: BINARY } else null
            val afterText = after.text
            when {
                change.existedBefore && before == null -> null
                afterText === UNKNOWN -> null
                beforeText === BINARY || afterText === BINARY -> LineDiff.Result(0, 0, null, binary = true)
                else -> LineDiff.diff(change.path, beforeText, afterText, maxChars = ChangeHistory.MAX_EDIT_CHARS)
            }
        }
        history.append(
            turnId,
            FileEdit(
                path = change.path, callId = change.callId, toolName = change.toolName, at = now,
                added = diff?.added ?: 0, removed = diff?.removed ?: 0, diff = diff?.unified, binary = diff?.binary == true,
                afterSha256 = after.sha256,
            ),
            edits,
        )
    }

    /**
     * What the agent left at a path, as change records keep it: its SHA-256 (null: nothing there, or a folder), and its
     * text for the diff (null: nothing there; [BINARY]: not text, or too large; [UNKNOWN]: no diff can be shown).
     */
    private class After(val sha256: String?, val text: String?)

    /**
     * [After] for [file], where [left] says what the tool left ([FileChange.left]; null: read [file] now, as before).
     * While [file] is still as the agent left it, everything is read from it, exactly as without [left]. Once it isn't
     * (another app saved it in between), the other version is never shown as the agent's: the diff is of the text
     * the tool wrote, or there's none.
     */
    private fun afterOf(left: LeftState?, file: StoredItem, afterExists: Boolean, isDirectory: Boolean): After {
        val present = left as? LeftState.Present
        val same = present == null || (file.isFile && sha256(file) == present.sha256)
        val sha256 = present?.sha256 ?: if (afterExists && file.isFile) sha256(file) else null
        val written = present?.text
        val text = when {
            isDirectory || !afterExists -> null
            same -> textOf(file) ?: BINARY
            // As textOf would have read it: too large or not text can't be diffed.
            written != null -> written.takeUnless { it.toByteArray().size > MAX_DIFF_FILE_BYTES || LineDiff.isBinary(it) } ?: BINARY
            else -> UNKNOWN
        }
        return After(sha256, text)
    }

    /**
     * [left], or null (read the file, as before) when the turn's row for the path already holds what's on disk now and
     * [left] says otherwise: this record came after a later edit by another run of the same turn (a helper released the
     * file's lock before recording), so the disk is the agents' own newer version, not another app's.
     */
    private fun leftOf(left: LeftState?, base: FileChangeEntity?, file: StoredItem): LeftState? {
        val present = left as? LeftState.Present
        val standing = base?.afterSha256
        val newer = present != null && standing != null && standing != present.sha256 && file.isFile && sha256(file) == standing
        return if (newer) null else left
    }

    override suspend fun record(change: FileChange) = withContext(io) {
        lock.withLock {
            val turnId = change.owner.turnId
            val existing = dao.get(turnId, change.path)
            // Changed again after the user undid it in this turn: track afresh from this change.
            val base = existing?.takeIf { it.undoneAt == null }
            if (existing != null && base == null) {
                dao.delete(existing.seq)
                history.clearPath(turnId, change.path)
                counted(-existing.diffLength)
            }
            val existedBefore = base?.existedBefore ?: change.existedBefore
            val beforeTrashId = if (base != null) base.beforeTrashId else change.beforeTrashId
            // A workspace file, or one in a connected folder (docs/design/connected-folders.md).
            val file = workspace.storedItem(change.path)
            // What the tool left decides, not what's there by now (docs/design/change-tracking.md, "What the agent left").
            val left = leftOf(change.left, base, file)
            val afterExists = left?.let { it is LeftState.Present } ?: file.exists
            val isDirectory = change.isDirectory || (left == null && afterExists && file.isDirectory) || base?.isDirectory == true
            if (!existedBefore && !afterExists) {
                // Created and removed within the turn: nothing to show or undo.
                base?.let { dao.delete(it.seq) }
                history.clearPath(turnId, change.path)
                counted(-(base?.diffLength ?: 0))
                return@withLock
            }
            val after = afterOf(left, file, afterExists, isDirectory)
            val diff = if (isDirectory) null else diffOf(change.path, existedBefore, beforeTrashId, after.text)
            val now = clock()
            // The edit history never fails the record: it's detail on top of the row.
            runCatching { recordEdit(change, after, isDirectory, now) }
            val row = FileChangeEntity(
                seq = base?.seq ?: 0,
                conversationId = change.owner.conversationId,
                turnId = turnId,
                path = change.path,
                callId = change.callId,
                toolName = change.toolName,
                existedBefore = existedBefore,
                beforeTrashId = beforeTrashId,
                isDirectory = isDirectory,
                afterSha256 = after.sha256,
                afterExists = afterExists,
                added = diff?.added ?: 0,
                removed = diff?.removed ?: 0,
                diff = diff?.unified,
                binary = diff?.binary == true,
                createdAt = base?.createdAt ?: now,
                updatedAt = now,
            )
            if (base == null) dao.insert(row) else dao.update(row)
            counted(row.diffLength - (base?.diffLength ?: 0))
            prune(change.owner.conversationId, newRow = base == null)
        }
    }

    /** Whether change [id] can be undone, and whether the file changed since the agent left it. */
    suspend fun check(id: Long): UndoCheck = withContext(io) {
        val row = dao.bySeq(id) ?: return@withContext UndoCheck(false, UndoBlock.NOT_TRACKED)
        check(row)
    }

    /**
     * [check] for every change of a turn that still stands: changed since if any file changed. When none can be undone,
     * a folder to connect again is the reason given, as the user can do something about that one; else the first.
     */
    suspend fun checkTurn(conversationId: String, turnId: String): UndoCheck = withContext(io) {
        val rows = dao.turn(conversationId, turnId).filter { it.undoneAt == null }
        if (rows.isEmpty()) return@withContext UndoCheck(false, UndoBlock.NOTHING_LEFT)
        val checks = rows.map { check(it) }
        val why = (checks.firstOrNull { it.blocked == UndoBlock.FOLDER_GONE } ?: checks.first()).takeIf { checks.all { c -> c.blocked != null } }
        UndoCheck(checks.any { it.changedSince }, why?.blocked, why?.folder)
    }

    /** Never throws: a file that can't be looked at is a reason not to touch it ([UndoBlock.UNREADABLE]). */
    private fun check(row: FileChangeEntity): UndoCheck = runCatching {
        val blocked = when {
            row.undoneAt != null -> UndoBlock.NOTHING_LEFT
            row.existedBefore && beforePayload(row.beforeTrashId) == null ->
                if (ShellSnapshots.parseRef(row.beforeTrashId) != null) UndoBlock.SNAPSHOT_GONE else UndoBlock.TRASH_GONE
            workspace.leadsElsewhere(row.path) -> UndoBlock.UNREADABLE
            else -> null
        }
        UndoCheck(blocked == null && changedSince(row), blocked)
    }.getOrElse { e ->
        if (e is FolderNotConnectedException) UndoCheck(false, if (e.taken) UndoBlock.FOLDER_TAKEN else UndoBlock.FOLDER_GONE, e.folder) else UndoCheck(false, UndoBlock.UNREADABLE)
    }

    /**
     * Undoes the changes [ids]: each path goes back to how it was before its turn changed it. What's
     * there now goes to the trash first, so the undo can be undone from Workspace → Trash. Later
     * changes are undone first. Returns the paths put back, which the chats that had read them must read
     * again ([FileReads.invalidate]), and the ones that couldn't be.
     */
    suspend fun undo(ids: List<Long>): UndoOutcome = withContext(io) {
        lock.withLock { undoLocked(ids) }
    }

    private suspend fun undoLocked(ids: List<Long>): UndoOutcome {
        val rows = ids.mapNotNull { dao.bySeq(it) }.filter { it.undoneAt == null }.sortedByDescending { it.seq }
        val restored = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        val incomplete = linkedSetOf<String>()
        for (row in rows) {
            // An older change of a path whose later one couldn't be undone stays too.
            if (row.path in failed || row.path in incomplete) continue
            // So does one of a folder around such a path, which would take it along, or of something in such a folder.
            val held = (failed + incomplete).any { isInside(it, row.path) || isInside(row.path, it) }
            val problem = if (!held && check(row).blocked == null) runCatching { putBack(row) } else null
            when {
                problem?.isSuccess == true -> {
                    dao.markUndone(row.seq, clock())
                    restored += row.path
                }
                // Not as it was: the put-back broke off, or a later change of the path is undone and this one isn't.
                problem?.exceptionOrNull() is RestoreIncompleteException || row.path in restored -> incomplete += row.path
                else -> failed += row.path
            }
        }
        return UndoOutcome((restored - failed - incomplete).toList(), failed.toList(), incomplete.toList())
    }

    private fun isInside(path: String, folder: String) = path.startsWith("$folder/")

    /**
     * Puts [row]'s path back as it was before its turn, or throws and leaves it as it is; [RestoreIncompleteException]
     * when it couldn't be left so.
     */
    private fun putBack(row: FileChangeEntity) {
        val target = workspace.itemToUndo(row.path, row.beforeTrashId)
        try {
            putBack(row, target)
        } catch (e: RestoreIncompleteException) {
            target.invalidate(reads)
            throw e
        }
        target.invalidate(reads)
    }

    private fun putBack(row: FileChangeEntity, target: StoredItem) {
        val shell = ShellSnapshots.parseRef(row.beforeTrashId)
        if (row.existedBefore && shell != null) {
            // A command's change: the snapshot's blob is copied back (other snapshots share it).
            workspace.restoreCopy(row.path, beforePayload(row.beforeTrashId)!!, shell.second)
        } else if (row.existedBefore) {
            workspace.restore(row.beforeTrashId!!, allowRecovered = false)
        } else if (target.exists) {
            target.trash(TrashEntry.Reason.DELETED)
        }
    }

    /**
     * What rewinding the chat past [turnIds] (the later turns, docs/design/rewind.md) would do to each path they
     * changed and haven't been undone: put it back as it was before the oldest of them, unless it changed since
     * the newest left it ([RewindFile.State.CHANGED_SINCE]) or an earlier version is gone. Sorted by path.
     */
    suspend fun rewindPlan(conversationId: String, turnIds: List<String>): List<RewindFile> = withContext(io) {
        rewindGroups(conversationId, turnIds).map { it.first }
    }

    /**
     * Rewinds [turnIds]: every path [rewindPlan] would restore goes back, later changes first, each through
     * [undo]'s steps (what's there now goes to the trash first, readers must read again). A path that changed
     * since, or whose earlier version is gone, is left exactly as it is and reported. Checked again here, under
     * the same lock as recording, so a change made after the user looked at the plan is never overwritten.
     */
    suspend fun rewind(conversationId: String, turnIds: List<String>): RewindOutcome = withContext(io) {
        lock.withLock {
            val groups = rewindGroups(conversationId, turnIds)
            val restore = groups.filter { it.first.state == RewindFile.State.RESTORE }
            val undone = undoLocked(restore.flatMap { g -> g.second.map { it.seq } })
            // One that couldn't be put back after all is reported with the ones left as they are.
            val files = groups.map { (file, _) -> if (file.path in undone.failed) file.copy(state = RewindFile.State.BLOCKED) else file }
            RewindOutcome(undone.restored, files.filter { it.state != RewindFile.State.RESTORE }, undone.incomplete)
        }
    }

    /** Why a path whose changes are [blocked] stays, or null when none is. An earlier version that's gone counts before a folder to connect again. */
    private fun blockedState(blocked: List<UndoBlock>): RewindFile.State? = when {
        blocked.isEmpty() -> null
        UndoBlock.UNREADABLE in blocked -> RewindFile.State.BLOCKED
        blocked.all { it == UndoBlock.FOLDER_GONE || it == UndoBlock.FOLDER_TAKEN } -> RewindFile.State.FOLDER_GONE
        else -> RewindFile.State.GONE
    }

    private suspend fun rewindGroups(conversationId: String, turnIds: List<String>): List<Pair<RewindFile, List<FileChangeEntity>>> {
        val rows = turnIds.distinct().flatMap { dao.turn(conversationId, it) }.filter { it.undoneAt == null }
        val byCommandIn = rows.map { it.turnId }.distinct().associateWith { turn ->
            history.forTurn(turn).filter { it.toolName == ShellSnapshots.TOOL }.mapTo(HashSet()) { it.path }
        }
        val groups = rows.groupBy { it.path }.map { (path, group) ->
            val newestFirst = group.sortedByDescending { it.seq }
            val newest = newestFirst.first()
            val oldest = newestFirst.last()
            val checks = newestFirst.map { check(it) }
            val blocked = checks.mapNotNull { it.blocked }
            val state = blockedState(blocked) ?: if (checks.first().changedSince) RewindFile.State.CHANGED_SINCE else RewindFile.State.RESTORE
            val kind = when {
                !oldest.existedBefore -> TrackedChange.Kind.CREATED
                !newest.afterExists -> TrackedChange.Kind.DELETED
                else -> TrackedChange.Kind.MODIFIED
            }
            val byCommand = group.any { row ->
                row.toolName == ShellSnapshots.TOOL || ShellSnapshots.parseRef(row.beforeTrashId) != null ||
                    path in byCommandIn.getValue(row.turnId)
            }
            RewindFile(path, kind, state, isDirectory = group.any { it.isDirectory }, byCommand = byCommand) to newestFirst
        }.sortedBy { it.first.path }
        // A folder stays when something that changed in it later stays: putting the folder back would take that along.
        val left = groups.filter { it.first.state != RewindFile.State.RESTORE }
        return groups.map { (file, changes) ->
            val holds = left.any { (other, newer) -> isInside(other.path, file.path) && newer.first().seq > changes.last().seq }
            (if (holds && file.state == RewindFile.State.RESTORE) file.copy(state = RewindFile.State.BLOCKED) else file) to changes
        }
    }

    /** Undoes every change of [turnId] that still stands; see [undo]. */
    suspend fun undoTurn(conversationId: String, turnId: String): UndoOutcome =
        undo(dao.turn(conversationId, turnId).filter { it.undoneAt == null }.map { it.seq })

    /** Throws when it can't be known ([Workspace.itemToUndo]). */
    private fun changedSince(row: FileChangeEntity): Boolean {
        val file = workspace.itemToUndo(row.path, row.beforeTrashId)
        if (!row.afterExists) return file.exists
        if (!file.exists) return true
        if (row.isDirectory) return !file.isDirectory
        return !file.isFile || sha256(file) != row.afterSha256
    }

    /** The net diff from the path's "before" to [afterText] ([After.text]). */
    private fun diffOf(path: String, existedBefore: Boolean, beforeTrashId: String?, afterText: String?): LineDiff.Result? {
        val before = if (existedBefore) {
            val payload = beforePayload(beforeTrashId)?.takeIf { it.isFile } ?: return null
            textOf(payload) ?: return LineDiff.Result(0, 0, null, binary = true)
        } else {
            null
        }
        if (afterText === UNKNOWN) return null
        if (afterText === BINARY) return LineDiff.Result(0, 0, null, binary = true)
        return LineDiff.diff(path, before, afterText, maxChars = MAX_DIFF_CHARS_PER_FILE)
    }

    /** A file's text for diffing, or null when it's too large to diff or isn't text. */
    private fun textOf(file: File): String? = textOf(FileStored(file))

    private fun textOf(item: StoredItem): String? {
        if (!item.isFile || item.length > MAX_DIFF_FILE_BYTES) return null
        val text = item.open().use { it.readBytes() }.decodeToString()
        return text.takeUnless(LineDiff::isBinary)
    }

    /** A trash copy on disk, read like a stored item. */
    private class FileStored(val file: File) : StoredItem {
        override val exists get() = file.exists()
        override val isDirectory get() = file.isDirectory
        override val length get() = file.length()
        override fun open() = file.inputStream()
        override fun trash(reason: TrashEntry.Reason) = error("A trash copy isn't trashed.")
        override fun invalidate(reads: FileReads) = Unit
    }

    private fun counted(delta: Long) {
        diffChars = diffChars?.plus(delta)
    }

    /** In characters (code points) as SQLite's LENGTH counts them, the unit [pruneAll] sets [diffChars] in. */
    private val FileChangeEntity.diffLength: Long get() = diff?.let { it.codePointCount(0, it.length) }?.toLong() ?: 0L

    /**
     * Keeps the latest [MAX_TURNS_PER_CHAT] turns of [conversationId] (only a [newRow] can add a turn), and
     * [MAX_DIFF_CHARS] of diff text overall: the whole table is summed only when the running total passes it
     * (or isn't known yet), or the edit histories outgrow their cap.
     */
    private suspend fun prune(conversationId: String, newRow: Boolean) {
        if (newRow) {
            val old = dao.turnsNewestFirst(conversationId).drop(MAX_TURNS_PER_CHAT)
            if (old.isNotEmpty()) {
                counted(-old.sumOf { turn -> dao.turn(conversationId, turn).sumOf { it.diffLength } })
                dao.deleteTurns(old)
                history.deleteTurns(old)
            }
        }
        val total = diffChars
        if (total == null || total > MAX_DIFF_CHARS || history.overCap()) pruneAll()
    }

    /** The turns of [conversationId] with tracked changes, whose edit histories go with the chat ([forgetDeleted]). */
    suspend fun turnsOf(conversationId: String): List<String> = dao.turnsNewestFirst(conversationId)

    /** Chats [conversationIds] were deleted, their records with them: the edit histories of their [turnIds] and their command notes go too. False when some of it is still there. */
    suspend fun forgetDeleted(conversationIds: Collection<String>, turnIds: Collection<String>): Boolean = withContext(io) {
        lock.withLock {
            val histories = history.deleteTurns(turnIds)
            notes.forget(conversationIds) && histories
        }
    }

    /** Drops the oldest turns past [MAX_DIFF_CHARS] across chats, and the histories of turns no longer kept. */
    private suspend fun pruneAll() {
        val sizes = dao.turnSizesOldestFirst()
        var total = sizes.sumOf { it.chars }
        val drop = mutableListOf<String>()
        // The newest turn always stays, whatever its size.
        for (turn in sizes.dropLast(1)) {
            if (total <= MAX_DIFF_CHARS) break
            drop += turn.turnId
            total -= turn.chars
        }
        if (drop.isNotEmpty()) dao.deleteTurns(drop)
        diffChars = total
        // Edit histories go with their records (pruned here, or their chat deleted).
        history.retain(sizes.map { it.turnId }.toSet() - drop.toSet())
    }

    private fun FileChangeEntity.toTracked(edits: List<FileEdit> = emptyList()) = TrackedChange(
        id = seq,
        turnId = turnId,
        path = path,
        kind = when {
            !existedBefore -> TrackedChange.Kind.CREATED
            !afterExists -> TrackedChange.Kind.DELETED
            else -> TrackedChange.Kind.MODIFIED
        },
        added = added,
        removed = removed,
        diff = diff,
        binary = binary,
        isDirectory = isDirectory,
        undone = undoneAt != null,
        canUndo = undoneAt == null && (!existedBefore || beforePayload(beforeTrashId) != null),
        updatedAt = updatedAt,
        edits = edits,
        byCommand = toolName == ShellSnapshots.TOOL || edits.any { it.toolName == ShellSnapshots.TOOL } || ShellSnapshots.parseRef(beforeTrashId) != null,
        beforeInSnapshot = ShellSnapshots.parseRef(beforeTrashId) != null,
        callId = callId,
        toolName = toolName,
        undoneAt = undoneAt,
    )

    private fun sha256(file: File): String = sha256(FileStored(file))

    private fun sha256(file: StoredItem): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.open().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Turns with changes each chat keeps. */
        const val MAX_TURNS_PER_CHAT = 30

        /** Diff text kept across all chats (about 8 MB of ASCII). */
        const val MAX_DIFF_CHARS = 8_000_000L

        /** A single file's diff text; larger diffs keep only their line counts. */
        const val MAX_DIFF_CHARS_PER_FILE = 200_000

        /** Files larger than this aren't diffed (their change is still tracked and can be undone). */
        const val MAX_DIFF_FILE_BYTES = 2L * 1024 * 1024

        /** The tool name a change found between two tool edits gets: most often a command the agent ran. */
        const val OUTSIDE_TOOL = "command"

        /** Stands for a file that can't be diffed as text (binary, or too large); compared by identity. */
        private val BINARY = String(charArrayOf('\u0000'))

        /** Stands for an "after" whose text isn't known (the file changed since, and the tool didn't give it); compared by identity. */
        private val UNKNOWN = String(charArrayOf('\u0000'))
    }
}
