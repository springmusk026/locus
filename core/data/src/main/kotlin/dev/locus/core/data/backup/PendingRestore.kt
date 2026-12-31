package dev.locus.core.data.backup

import android.content.Context
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.datastore.DataStoreFiles
import dev.locus.core.model.FileTrees
import java.io.File
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException

/**
 * Swaps a verified, staged backup into place while nothing has the files open: at the very start of
 * the next process, before Hilt builds Room, DataStore or the workspace (call it from
 * `Application.attachBaseContext`, which runs before any ContentProvider).
 *
 * The swap is all-or-nothing (docs/design/backup.md, "Applying a restore"). The staging folder
 * ([root]) holds `staged/` (from [BackupArchive.extract]) and these markers, read in this order:
 *
 * - `COMMITTED`: every staged part is in place. Only the old copies are left to delete. A workspace swap moves
 *   the remote sync state aside too, so it is gone before anything can sync and comes back on a rollback. A database
 *   swap does the same with the chat list's staged deletes, which name chats of the old database.
 *   With `DATABASE_UNCONFIRMED` beside it, Room hasn't opened the restored database yet: the journal and every
 *   old copy are kept until it has ([confirmDatabase]). If it can't, the next start rolls the whole restore back
 *   from the journal, as for a swap that stopped part-way, so the database, settings, agent-home, workspace,
 *   remote sync state, staged deletes and vault all go back to how they were together.
 * - `JOURNAL`: targets may have moved. Without `COMMITTED` it's rolled back: the old copies go back,
 *   and anything already moved in is removed. It lists each target and whether it existed, so a
 *   target that's present now but wasn't before is known to be from the backup.
 * - `STARTED` (renamed from `CONFIRMED` as the first step): an attempt began but nothing was touched;
 *   reported as failed, not tried again.
 * - `CONFIRMED`: the user confirmed; the swap runs.
 * - None of them: a cancelled or interrupted preview, deleted.
 *
 * A failed or interrupted swap is never tried again by itself. It's rolled back, the stage is
 * deleted, and [failure] records it for the app to tell the user once.
 *
 * 0.1.2 and 0.1.3 wrote a `READY` marker instead, but could never apply it ([forApp] threw in
 * `attachBaseContext`). Such a stage may be weeks old by now, so it's discarded, not applied over
 * what the user has done since.
 */
class PendingRestore internal constructor(
    internal val root: File,
    internal val database: File,
    internal val settings: File,
    internal val agentHome: File,
    internal val workspace: File,
    /** The vault's encrypted file (`files/datastore/secrets.enc`); replaced only when the backup has the vault. */
    internal val vault: File,
    /** Where a failed restore is recorded; outside [root], so deleting the stage keeps it. */
    internal val failureFile: File = File(root.path + "-failed"),
    /**
     * Present from the moment a restore cancels scheduled tasks until they're scheduled again from
     * whichever database is in place; holds the reason when that failed. Outside [root].
     */
    internal val rescheduleFile: File = File(root.path + "-reschedule"),
    /**
     * Where the workspace's sync state with a linked SSH machine is kept (`files/remote-sync`). It describes the
     * workspace as it was, so a restore that brings in a workspace takes it away with the old one ([swap]).
     */
    internal val remoteSync: File = File(root.path + "-remote-sync"),
    /**
     * The chat list's deletes still in their undo window (`no_backup/staged-deletes.json`). They name chats of the old
     * database, so a restore that brings in a database takes them away with it: the next start must not delete a chat
     * the backup brought back.
     */
    internal val stagedDeletes: File = File(root.path + "-staged-deletes"),
    /**
     * Says the database's old run chats were checked (`no_backup/run-chats-checked`, `RunChatsChecked`). True of the old
     * database only: a restored one goes without it, so its run chats are checked before any is deleted (#856).
     */
    internal val runChatsChecked: File = File(root.path + "-run-chats-checked"),
    /**
     * The names of the restored connectors something was left out of (a backup without keys), and of those that wait for
     * a review ([ConnectorNames]), for the restore notice; written when a restore is final ([finish]), deleted when the user has seen it. Outside [root].
     */
    internal val missingFile: File = File(root.path + "-connectors"),
    internal val fs: RestoreFs = RestoreFs(),
) {
    val staged: File get() = File(root, "staged")

    /**
     * Where the backup's vault is staged, already encrypted the way the vault stores its own file
     * (`SecretStore.writeVaultFile`). It's swapped in with everything else, so a rollback keeps the
     * vault from before too.
     */
    val stagedVault: File get() = File(staged, STAGED_VAULT)
    private val confirmed: File get() = File(root, CONFIRMED)
    private val started: File get() = File(root, STARTED)
    private val journal: File get() = File(root, JOURNAL)
    private val committed: File get() = File(root, COMMITTED)
    private val unconfirmed: File get() = File(root, DATABASE_UNCONFIRMED)
    private val missingStaged: File get() = File(root, CONNECTORS_MISSING)

    /** Every file or folder a restore may replace, by the name the journal uses. */
    private val targets: Map<String, File>
        get() = linkedMapOf(
            DB to database,
            // The old database's WAL, shared memory and rollback journal belong to it: left beside the
            // restored one, SQLite would replay them into it. They're moved aside with it, and put
            // back with it on a rollback.
            "$DB-wal" to File(database.path + "-wal"),
            "$DB-shm" to File(database.path + "-shm"),
            "$DB-journal" to File(database.path + "-journal"),
            SETTINGS to settings,
            AGENT_HOME to agentHome,
            WORKSPACE to workspace,
            VAULT to vault,
            REMOTE_SYNC to remoteSync,
            STAGED_DELETES to stagedDeletes,
            RUN_CHATS_CHECKED to runChatsChecked,
        )

    /** Marks the stage as confirmed; it's applied on the next start. Whole or not at all: a full disk leaves no marker. */
    fun markReady() {
        fs.write(confirmed, System.currentTimeMillis().toString())
    }

    /**
     * Takes [markReady] back when the restore was given up after it: the stage isn't applied, and may be changed again.
     * False when the marker couldn't be deleted; the stage must then stay whole, since the next start applies it.
     */
    fun unconfirm(): Boolean {
        confirmed.delete()
        return !confirmed.exists()
    }

    /**
     * Throws away a stage that wasn't confirmed. A swap's own markers stay: a `JOURNAL` is what lets the
     * next start put the user's previous files back after a rollback that couldn't finish, and `COMMITTED`
     * what lets it delete the old copies. Only the start that finishes the swap ([apply]) removes them.
     */
    fun discard() {
        if (!swapInProgress()) {
            FileTrees.delete(root)
            return
        }
        root.listFiles()?.filter { it.name !in SWAP_MARKERS }?.forEach { FileTrees.delete(it) }
    }

    /**
     * Moves an unconfirmed stage out of the way with one rename, so the caller can delete it off the main
     * thread; it can hold a whole workspace. Returns where it went, or null when there's nothing to move, or
     * a swap's markers are there (see [discard]: they're never moved). [sweepDiscarded] deletes what a process
     * that died before deleting it left.
     */
    fun setAside(): File? {
        if (!root.exists() || swapInProgress()) return null
        val aside = File(root.path + DISCARDED + System.nanoTime())
        return aside.takeIf { root.renameTo(it) }
    }

    /** Deletes stages [setAside] moved away whose deletion never finished (the process died first). */
    fun sweepDiscarded() {
        val prefix = root.name + DISCARDED
        root.parentFile?.listFiles { f -> f.name.startsWith(prefix) }?.forEach { FileTrees.delete(it) }
    }

    /**
     * True while an earlier swap left work for the next start: a rollback that couldn't finish (the
     * user's previous files are still aside) or old copies to delete. A new restore waits until then:
     * staging it would risk the files that rollback needs.
     */
    fun swapInProgress(): Boolean = journal.exists() || committed.exists()

    /**
     * Applies a confirmed stage, or finishes or rolls back a swap an earlier process left half-done.
     * Returns true if a backup is now in place. A failure is rolled back and recorded in [failure];
     * it doesn't throw for that.
     */
    fun apply(): Boolean {
        if (!root.exists()) return false
        return when {
            committed.exists() && databaseGaveUp() -> rollBackUnopened()
            committed.exists() -> {
                finish()
                true
            }
            journal.exists() || started.exists() || unconfirmed.exists() -> {
                // A process died mid-swap. Rolling back is the one unambiguous direction: a part may
                // have been half-copied, and the stage may be part-moved. Without a journal nothing
                // was touched yet; the attempt is still reported, not repeated. A rollback of a restored
                // database that couldn't be opened, stopped part-way (or before it was recorded), keeps its reason.
                fail(openRecord()?.second ?: "Locus stopped while the backup was being put in place.")
                false
            }
            confirmed.exists() -> swap()
            else -> {
                // A cancelled preview, or a legacy `READY` stage.
                discard()
                false
            }
        }
    }

    /** The last restore that didn't finish, until [clearFailure]. */
    fun failure(): RestoreFailure? {
        if (!failureFile.isFile) return null
        val lines = runCatching { failureFile.readLines() }.getOrNull() ?: return null
        return RestoreFailure(
            at = lines.getOrNull(0)?.toLongOrNull() ?: 0,
            rolledBack = lines.getOrNull(1) != "partial",
            reason = lines.drop(2).joinToString("\n"),
        )
    }

    /** The user has seen the notice. */
    fun clearFailure() {
        failureFile.delete()
    }

    /**
     * Notes which of the staged backup's active connectors, or of those [held] as drafts because they run a command,
     * something was left out of ([RestoredConnectors]), and which [held] ones only wait for a review, so the restore
     * notice can name them once the restore is final. Kept with the stage: a restore that rolls back takes it away with
     * the rest, and says nothing.
     */
    fun noteMissingConnectors(held: Set<String> = emptySet()) {
        // Never a reason to refuse a restore: without the note, the notice just says nothing.
        runCatching {
            val home = File(staged, BackupArchive.AGENT_HOME)
            fs.write(missingStaged, ConnectorNames(RestoredConnectors.missing(home, held), RestoredConnectors.waiting(home, held)).text())
        }
    }

    /** The connectors the last restore that finished left incomplete, until [clearMissingConnectors]; null if none. */
    fun missingConnectors(): List<String>? = connectorNames()?.missing?.ifEmpty { null }

    /** The connectors that restore left waiting for a review, until [clearMissingConnectors]; null if none. */
    fun waitingConnectors(): List<String>? = connectorNames()?.waiting?.ifEmpty { null }

    private fun connectorNames(): ConnectorNames? = runCatching { ConnectorNames.of(missingFile.readText()) }.getOrNull()

    /** The user has seen the notice naming them. */
    fun clearMissingConnectors() {
        runCatching {
            missingFile.delete()
            // A cleanup cut short left the note in the stage: without it, the next start doesn't say it again.
            if (committed.exists() && !unconfirmed.exists()) missingStaged.delete()
        }
    }

    /** Records that scheduled tasks are about to be cancelled for a restore and must be scheduled again. */
    fun owesReschedule() {
        rescheduleFile.parentFile?.mkdirs()
        rescheduleFile.writeText("")
    }

    /** True until [rescheduled]: tasks were cancelled for a restore (applied or not) and aren't back yet. */
    fun rescheduleOwed(): Boolean = rescheduleFile.exists()

    /** Scheduled tasks are registered again. */
    fun rescheduled() {
        rescheduleFile.delete()
    }

    /** Scheduling tasks again failed: still owed, so the next start tries again, and [reason] is shown. */
    fun rescheduleFailed(reason: String) {
        rescheduleFile.parentFile?.mkdirs()
        rescheduleFile.writeText(reason.ifBlank { "Unknown error" })
    }

    /** Why scheduling tasks again failed, until [clearRescheduleFailure]; null if it didn't. */
    fun rescheduleFailure(): String? = runCatching { rescheduleFile.readText() }.getOrNull()?.takeIf { it.isNotBlank() }

    /** The user has seen the reschedule notice; the tasks stay owed until they're scheduled. */
    fun clearRescheduleFailure() {
        if (rescheduleFile.exists()) rescheduleFile.writeText("")
    }

    private fun swap(): Boolean {
        val moves = buildList {
            File(staged, BackupArchive.DATABASE_ENTRY).takeIf { it.isFile }?.let { add(it to DB) }
            File(staged, BackupArchive.SETTINGS_ENTRY).takeIf { it.isFile }?.let { add(it to SETTINGS) }
            File(staged, BackupArchive.AGENT_HOME).takeIf { it.isDirectory }?.let { add(it to AGENT_HOME) }
            File(staged, BackupArchive.WORKSPACE).takeIf { it.isDirectory }?.let { add(it to WORKSPACE) }
            stagedVault.takeIf { it.isFile }?.let { add(it to VAULT) }
        }
        // The database's sidecar files and staged deletes go aside with it. So does the remote sync state when the
        // workspace is replaced: nothing comes in their place, and they're put back by a rollback like any other old copy.
        val aside = moves.flatMap { (_, key) ->
            when (key) {
                DB -> targets.keys.filter { it.startsWith(DB) } + OF_DATABASE
                WORKSPACE -> listOf(WORKSPACE, REMOTE_SYNC)
                else -> listOf(key)
            }
        }
        try {
            // 1. One attempt only: if this process dies before the journal exists, the next start
            // finds STARTED, knows nothing was touched, and reports it instead of trying again.
            fs.rename(confirmed, started)
            // Leftovers of an older version's swap, never of ours: with no journal there's nothing to roll back.
            aside.forEach { key ->
                val target = targets.getValue(key)
                val old = old(target)
                if (old.exists()) {
                    if (target.exists()) fs.delete(old) else fs.rename(old, target)
                }
            }
            // 2. Record what exists now, before touching anything. From here on a crash rolls back.
            fs.write(journal, aside.joinToString("\n") { "$it ${if (targets.getValue(it).exists()) 1 else 0}" })
            // 3. Every target aside.
            aside.forEach { key ->
                val target = targets.getValue(key)
                if (target.exists()) fs.rename(target, old(target))
            }
            // 4. Every staged part in.
            moves.forEach { (from, key) ->
                val target = targets.getValue(key)
                target.parentFile?.mkdirs()
                try {
                    fs.rename(from, target)
                } catch (_: IOException) {
                    // Same filesystem in practice; copy as a fallback. A partial copy is removed by the rollback.
                    fs.copy(from, target)
                }
            }
            // 5. The point of no return. Until Room has opened the restored database, the old copies stay.
            if (moves.any { it.second == DB } && old(database).exists()) fs.write(unconfirmed, "0")
            fs.write(committed, System.currentTimeMillis().toString())
        } catch (e: Exception) {
            fail("${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            return false
        }
        finish()
        return true
    }

    /**
     * After `COMMITTED`: deletes the old copies and the stage. Repeated on the next start if it stops. While Room
     * hasn't opened the restored database (`DATABASE_UNCONFIRMED`), only the stage goes: the journal and the old
     * copies are what a rollback needs.
     */
    private fun finish() {
        clearFailure()
        var missing: String? = null
        // Only exceptions are caught here and below: an Error is treated like the process dying.
        try {
            if (unconfirmed.exists()) {
                if (old(database).exists() && journal.exists()) {
                    root.listFiles()?.filter { it.name !in SWAP_MARKERS }?.forEach(fs::delete)
                    return
                }
                // Nothing to roll back to: there's nothing to wait for.
                fs.delete(unconfirmed)
            }
            // Final now, so what was left out is said from here on. Written before the stage goes, so a stop part-way can't
            // lose it; a failure (a full disk) never holds the cleanup up, and is tried again once that has freed space.
            missing = runCatching { missingStaged.takeIf { it.isFile }?.readText() }.getOrNull()
            if (missing?.let { names -> runCatching { publishMissing(names) }.isSuccess } == true) missing = null
            targets.values.forEach { old(it).takeIf(File::exists)?.let(fs::delete) }
            // The journal goes before the stage, so a stop part-way never leaves a journal without COMMITTED.
            fs.delete(journal)
            fs.delete(root)
        } catch (_: Exception) {
            // The restore is in place; the next start deletes what's left.
        }
        missing?.let { names -> runCatching { publishMissing(names) } }
    }

    /** Writes the stage's [noteMissingConnectors] [names] to [missingFile], or deletes that when there are none. */
    private fun publishMissing(names: String) {
        if (names.isBlank()) {
            if (missingFile.exists()) fs.delete(missingFile)
        } else {
            missingFile.parentFile?.mkdirs()
            fs.write(missingFile, names)
        }
    }

    /**
     * True while a committed restore waits for Room to open the restored database ([confirmDatabase]); the
     * user's previous files are still kept aside until then.
     */
    fun databaseUnconfirmed(): Boolean = committed.exists() && unconfirmed.exists()

    /**
     * Opens the restored database with [open] (any query through Room: it runs the migrations and checks the
     * schema) at startup. When it works, the old copies are deleted ([databaseOpened]). It's tried [attempts] times,
     * with [pause] between them, so a passing error (the disk full for a moment) doesn't undo a restore whose data
     * then works; only when every attempt throws is that recorded, and the next start rolls the restore back. Each
     * start is counted once, before its first attempt: a process
     * that died during it (a crash in Room on another thread, say) counts as a try, and after [MAX_OPEN_TRIES]
     * of them the restore is rolled back too. A start that never gets this far (killed before, or a crash
     * elsewhere first) isn't counted. Does nothing when no restore is waiting. Returns false if the open failed.
     */
    suspend fun confirmDatabase(
        attempts: Int = OPEN_ATTEMPTS,
        pause: suspend () -> Unit = { delay(OPEN_RETRY_MS) },
        open: suspend () -> Unit,
    ): Boolean {
        if (!databaseUnconfirmed()) return true
        val tries = (openRecord()?.first ?: 0) + 1
        fs.write(unconfirmed, "$tries")
        var failure: Exception? = null
        for (attempt in 1..attempts.coerceAtLeast(1)) {
            if (attempt > 1) pause()
            failure = try {
                open()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            if (failure == null) break
        }
        if (failure == null) {
            databaseOpened()
        } else {
            runCatching { fs.write(unconfirmed, "$tries\n${failure.javaClass.simpleName}: ${failure.message.orEmpty()}") }
        }
        return failure == null
    }

    /**
     * Tries the open again in this process after [confirmDatabase] failed, while the restored database waits for
     * Room: after 30 seconds, then twice as long each time, up to 10 minutes. These tries aren't counted, and each
     * runs under [lock], so none overlaps another. When one works the restore is final ([databaseOpened]), so the next
     * start keeps it; while none does, the failure stays recorded and the next start rolls back as before.
     */
    suspend fun keepConfirming(lock: Mutex, pause: suspend (Long) -> Unit = { delay(it) }, open: suspend () -> Unit) {
        var wait = LATE_OPEN_FIRST_MS
        while (databaseUnconfirmed()) {
            pause(wait)
            wait = (wait * 2).coerceAtMost(LATE_OPEN_MAX_MS)
            lock.withLock {
                val opened = try {
                    databaseUnconfirmed() && run { open(); true }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (opened) databaseOpened()
            }
        }
    }

    /** Room has opened the restored database: the restore is final, and the old copies, journal and stage go. */
    fun databaseOpened() {
        if (!databaseUnconfirmed()) return
        // The marker first: from here on a stop part-way only leaves `COMMITTED`, which the next start finishes.
        runCatching { fs.delete(unconfirmed) }.onSuccess { finish() }
    }

    /** The tries [confirmDatabase] counted and, if the last one failed, why; null when there's no marker. */
    private fun openRecord(): Pair<Int, String?>? {
        val lines = runCatching { unconfirmed.readLines() }.getOrNull() ?: return null
        return (lines.firstOrNull()?.trim()?.toIntOrNull() ?: 0) to lines.drop(1).joinToString("\n").takeIf { it.isNotBlank() }
    }

    /** Whether the restored database is to be rolled back: it failed to open, or never finished opening. Never without an old copy. */
    private fun databaseGaveUp(): Boolean {
        val (tries, reason) = openRecord() ?: return false
        return journal.exists() && old(database).exists() && (reason != null || tries >= MAX_OPEN_TRIES)
    }

    /**
     * Rolls back a committed restore whose database Room couldn't open. Removing `COMMITTED` turns it into a swap
     * that stopped part-way, which [fail] rolls back from the journal (and the next start again, if this one
     * stops). Tasks are owed, so they're scheduled from the old database. Returns false: no backup is in place.
     */
    private fun rollBackUnopened(): Boolean {
        val (tries, failed) = openRecord() ?: (0 to null)
        val reason = failed ?: "Locus stopped $tries times while opening the restored database."
        try {
            owesReschedule()
            // The reason first, so a stop after this still reports it.
            if (failed == null) fs.write(unconfirmed, "$tries\n$reason")
            fs.delete(committed)
        } catch (_: Exception) {
            // Still committed: the next start tries again.
            return true
        }
        fail(reason)
        return false
    }

    /**
     * Puts every target back as the journal recorded it, deletes the stage, and records the failure.
     * If something can't be put back, the journal is kept (and nothing else marks the stage as
     * confirmed), so the next start tries the rollback again rather than the restore.
     */
    private fun fail(reason: String) {
        val restored = try {
            rollBack()
        } catch (_: Exception) {
            false
        }
        if (restored) {
            discard()
        } else {
            // Keep only the journal; the stage and CONFIRMED go, so the restore itself is never retried.
            // The record of a restored database that couldn't be opened stays too, for its reason (before the commit it has none).
            val keep = if (openRecord()?.second != null) setOf(JOURNAL, DATABASE_UNCONFIRMED) else setOf(JOURNAL)
            root.listFiles()?.filter { it.name !in keep }?.forEach { FileTrees.delete(it) }
        }
        try {
            failureFile.parentFile?.mkdirs()
            failureFile.writeText("${System.currentTimeMillis()}\n${if (restored) "rolled-back" else "partial"}\n$reason")
        } catch (_: IOException) {
            // Nothing to tell the user with, but the data itself is handled.
        }
    }

    /** Returns true if every target is as the journal found it. */
    private fun rollBack(): Boolean {
        // No journal yet: nothing was touched.
        if (!journal.exists()) return true
        val entries = journal.readLines().mapNotNull { line ->
            val (key, existed) = line.split(' ').takeIf { it.size == 2 } ?: return@mapNotNull null
            targets[key]?.let { key to (it to (existed == "1")) }
        }
        val (db, others) = entries.partition { it.first.startsWith(DB) }
        var ok = try {
            rollBackDatabase(db.map { it.second })
            true
        } catch (_: Exception) {
            false
        }
        val databaseBack = ok
        others.forEach { (key, entry) ->
            // These only go back beside the old database: beside the backup's, staged deletes would delete chats it brought back.
            if (key in OF_DATABASE && !databaseBack) return@forEach
            try {
                rollBackTarget(entry.first, entry.second)
            } catch (_: Exception) {
                ok = false
            }
        }
        if (ok) fs.delete(journal)
        return ok
    }

    /** One target, as the journal found it. Safe to repeat: each case leaves the next run the same or a later one. */
    private fun rollBackTarget(target: File, existed: Boolean) {
        val old = old(target)
        when {
            // Moved aside: whatever is at the target now came from the backup, perhaps half of it.
            old.exists() -> {
                if (target.exists()) fs.delete(target)
                fs.rename(old, target)
            }
            // Wasn't there before: anything there now came from the backup.
            !existed -> if (target.exists()) fs.delete(target)
            // Existed and never moved aside: still the user's own.
            else -> Unit
        }
    }

    /**
     * The database and its sidecar files, in an order that never leaves one database's WAL, shared memory or
     * rollback journal beside the other (SQLite would replay them into it), wherever it stops: the backup's
     * sidecars are removed first, then the old database is renamed over the backup's in one step (so there's never
     * a moment with no database, which Room would create empty), then the old sidecars come back. It stops at the
     * first failure, leaving a database with only its own sidecars (or none) for the next start to finish.
     */
    private fun rollBackDatabase(entries: List<Pair<File, Boolean>>) {
        val (main, sidecars) = entries.partition { it.first == database }
        sidecars.forEach { (target, existed) ->
            if ((old(target).exists() || !existed) && target.exists()) fs.delete(target)
        }
        main.forEach { (target, existed) ->
            val old = old(target)
            when {
                old.exists() -> fs.replace(old, target)
                !existed -> if (target.exists()) fs.delete(target)
                else -> Unit
            }
        }
        sidecars.forEach { (target, _) ->
            if (old(target).exists()) fs.rename(old(target), target)
        }
    }

    private fun old(target: File) = File(target.path + OLD_SUFFIX)

    companion object {
        private const val CONFIRMED = "CONFIRMED"
        private const val STARTED = "STARTED"
        private const val JOURNAL = "JOURNAL"
        private const val COMMITTED = "COMMITTED"

        /** With `COMMITTED`: Room hasn't opened the restored database yet. Holds the tries and why the last one failed. */
        private const val DATABASE_UNCONFIRMED = "DATABASE_UNCONFIRMED"

        /** What throwing a stage away keeps ([discard]): what the next start needs to finish or roll back a swap. */
        private val SWAP_MARKERS = setOf(JOURNAL, COMMITTED, DATABASE_UNCONFIRMED, CONNECTORS_MISSING)

        /** In the stage: the connectors to name once the restore is final ([noteMissingConnectors]). */
        private const val CONNECTORS_MISSING = "CONNECTORS_MISSING"

        /** Tries at opening a restored database that never finished before the restore is rolled back. */
        internal const val MAX_OPEN_TRIES = 3

        /** Attempts at opening the restored database in one start, and the pause between them. */
        private const val OPEN_ATTEMPTS = 3
        private const val OPEN_RETRY_MS = 2_000L

        /** The first pause before [keepConfirming] tries again, and the longest it grows to. */
        internal const val LATE_OPEN_FIRST_MS = 30_000L
        internal const val LATE_OPEN_MAX_MS = 600_000L
        internal const val OLD_SUFFIX = ".restore-old"

        /** What [setAside] appends to the stage's name, before a unique number. */
        private const val DISCARDED = "-discarded-"

        private const val DB = "database"
        private const val SETTINGS = "settings"
        private const val AGENT_HOME = "agent-home"
        private const val WORKSPACE = "workspace"
        private const val VAULT = "vault"
        private const val REMOTE_SYNC = "remote-sync"
        private const val STAGED_DELETES = "staged-deletes"
        private const val RUN_CHATS_CHECKED = "run-chats-checked"

        /** What describes the database it was made beside, and goes aside and comes back with it. */
        private val OF_DATABASE = listOf(STAGED_DELETES, RUN_CHATS_CHECKED)

        /** Not an archive entry: the archive's vault is JSON and stays in memory until it's staged as this. */
        internal const val STAGED_VAULT = "vault.enc"

        /**
         * The real locations, matching `DatabaseModule`, `DataStoreModule` and `DataModule`. Called
         * from `Application.attachBaseContext`, so it may only use the base context's own directories:
         * `applicationContext` is still null there.
         */
        fun forApp(context: Context) = PendingRestore(
            root = File(context.noBackupFilesDir, "restore"),
            database = context.getDatabasePath(DatabaseBackup.NAME),
            settings = DataStoreFiles.file(context, DataStoreFiles.SETTINGS),
            agentHome = File(context.filesDir, AGENT_HOME_DIR),
            workspace = File(context.filesDir, WORKSPACE_DIR),
            vault = DataStoreFiles.file(context, DataStoreFiles.SECRETS),
            remoteSync = File(context.filesDir, REMOTE_SYNC_DIR),
            stagedDeletes = File(context.noBackupFilesDir, STAGED_DELETES_FILE),
            runChatsChecked = File(context.noBackupFilesDir, RUN_CHATS_CHECKED_FILE),
        )

        const val AGENT_HOME_DIR = "agent-home"
        const val WORKSPACE_DIR = "workspace"

        /** Under `filesDir`; where `RemoteExecution` keeps what it last synced of each linked project. */
        const val REMOTE_SYNC_DIR = "remote-sync"

        /** Under `noBackupFilesDir`; where the chat list's `StagedDeleteStore` keeps deletes still in their undo window. */
        const val STAGED_DELETES_FILE = "staged-deletes.json"

        /** Under `noBackupFilesDir`; where `RunChatsChecked` notes that the database's old run chats were checked. */
        const val RUN_CHATS_CHECKED_FILE = "run-chats-checked"
    }
}

/** A restore that didn't finish. [rolledBack] is false if some of the old data couldn't be put back yet. */
data class RestoreFailure(val at: Long, val rolledBack: Boolean, val reason: String)

/** The file operations a swap makes, each throwing on failure; tests replace them to fail or stop at any step. */
internal open class RestoreFs {
    open fun rename(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("Couldn't move ${from.name} to ${to.path}")
    }

    /** Links are copied as links: the workspace being swapped can hold links Linux made (docs/design/linux-isolation.md). */
    open fun copy(from: File, to: File) {
        try {
            FileTrees.copy(from, to, overwrite = true)
        } catch (e: IOException) {
            throw IOException("Couldn't copy ${from.name}", e)
        }
    }

    /** Never follows a link: a link in the old workspace could point at the database just restored. */
    open fun delete(file: File) {
        if (!FileTrees.delete(file)) throw IOException("Couldn't delete ${file.path}")
    }

    /** Renames [from] over the file [to], replacing it in one step: [to] is never missing in between. */
    open fun replace(from: File, to: File) {
        try {
            java.nio.file.Files.move(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            throw IOException("Couldn't move ${from.name} to ${to.path}", e)
        }
    }

    /** Writes [text] to a temporary file, then renames it over [file], so [file] is whole or absent. */
    open fun write(file: File, text: String) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        rename(tmp, file)
    }
}
