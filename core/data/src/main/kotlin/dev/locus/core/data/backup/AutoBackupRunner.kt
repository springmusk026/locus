package dev.locus.core.data.backup

import java.util.Locale
import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.model.AutoBackupSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** The folder automatic backups write to (a SAF tree in the app, a fake in tests). */
interface BackupFolder {
    /** The names of the files in the folder. Throws [FolderLostException] when Locus can't open it any more. */
    fun names(): List<String>

    /** Makes a new, empty file called [name]. */
    fun create(name: String): NewBackupFile

    /** Opens the file called [name] to read. Throws an [IOException] if there isn't exactly one or it can't be opened. */
    fun open(name: String): InputStream

    /** How many bytes the folder says [name] has; null when it doesn't say. */
    fun size(name: String): Long? = null

    /**
     * Deletes the file called [name]; nothing to do if there is none. Throws an [IOException] if it couldn't be deleted,
     * or if several files have that name (some cloud folders allow it): one of them may be another phone's.
     */
    fun delete(name: String)
}

/** A file [BackupFolder.create] made: written once, or thrown away if the backup didn't finish. */
interface NewBackupFile {
    fun output(): OutputStream

    fun discard()
}

/** Locus has lost its access to the backup folder (the grant was revoked, or the folder is gone). */
class FolderLostException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Writes one encrypted backup to the stream [open] gives, and closes it ([BackupManager.backup]). Returns whether the
 * saved keys could be read to take them out ([BackupManifest.keysRead]).
 */
fun interface BackupWriter {
    suspend fun write(open: () -> OutputStream, password: CharArray): Boolean
}

/** Tells the user about a failed automatic backup, and takes the notice back once one works. */
interface AutoBackupAlerts {
    fun failed(outcome: AutoBackupOutcome, message: String?)

    fun clear()
}

/** What the worker does next. */
enum class AutoBackupRun { Done, Retry }

/**
 * One automatic backup (docs/design/backup.md, "Automatic backups"): the saved password, a new
 * `locus-auto-….locusbackup` in the chosen folder, then the oldest automatic backups beyond the
 * number to keep are deleted. Only the files this install recorded in that folder are ever deleted
 * ([ownRetentionVictims]), so phones sharing a folder keep their own. Nothing is written without the
 * password: there is no unencrypted backup.
 */
class AutoBackupRunner(
    private val store: AutoBackupStore,
    private val password: AutoBackupPassword,
    private val writer: BackupWriter,
    private val folders: (uri: String) -> BackupFolder,
    /** A manual backup is being written or a restore is under way ([BackupManager.busy]); agent runs don't count. */
    private val busy: () -> Boolean,
    private val alerts: AutoBackupAlerts,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Cancels the periodic schedule: the password has to be entered again first. */
    private val stopSchedule: () -> Unit = {},
    /** Checks a noted file an earlier process may have finished ([UnfinishedBackups]). */
    check: UnfinishedBackupCheck = UnfinishedBackupCheck(),
) {
    private val unfinished = UnfinishedBackups(store, check)

    private class Step(val outcome: AutoBackupOutcome, val message: String? = null, val transient: Boolean = false, val keysRead: Boolean = true)

    /** One run at a time in the process: the periodic job and Back up now never write at once. */
    private val lock = Mutex()

    /** Whether this run's file is whole: a stop after that lost nothing. */
    @Volatile private var whole = false

    /**
     * [attempt] counts from 0, as WorkManager's `runAttemptCount` does. Another run under way: [AutoBackupRun.Retry].
     * [outOfTime] is asked when the job is stopped: whether that was for the time Android gives background work.
     */
    suspend fun run(attempt: Int = 0, outOfTime: () -> Boolean = { false }): AutoBackupRun {
        if (!lock.tryLock()) return AutoBackupRun.Retry
        try {
            val settings = store.current()
            val uri = settings.folderUri
            return when {
                !settings.enabled || uri == null -> AutoBackupRun.Done
                busy() -> AutoBackupRun.Retry
                else -> notingTimeLimit(outOfTime) { attemptBackup(uri, settings.keep, attempt) }
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * [backup], with a stop for time recorded and told (#906): what a stopped job returns is ignored, so without this the
     * same backup could be cut off every night without a word. It's noted at the stop, beside [backup], which may need a
     * while to see it: Android may freeze or end the process by then. A stop for any other reason (unplugged, picked up) is
     * tried again as before.
     */
    private suspend fun notingTimeLimit(outOfTime: () -> Boolean, backup: suspend () -> AutoBackupRun): AutoBackupRun = coroutineScope {
        whole = false
        val watch = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (outOfTime() && !whole) withContext(NonCancellable) { record(Step(AutoBackupOutcome.OutOfTime)) }
            }
        }
        try {
            backup()
        } finally {
            watch.cancel()
        }
    }

    private suspend fun attemptBackup(uri: String, keep: Int, attempt: Int): AutoBackupRun {
        val step = when (val loaded = password.load()) {
            AutoBackupPassword.Loaded.Missing -> Step(AutoBackupOutcome.PasswordNeeded)
            AutoBackupPassword.Loaded.KeyLost -> Step(AutoBackupOutcome.KeyLost)
            AutoBackupPassword.Loaded.Unavailable -> Step(AutoBackupOutcome.KeyUnavailable, transient = true)
            is AutoBackupPassword.Loaded.Present -> try {
                backUp(uri, loaded.password, keep)
            } finally {
                loaded.password.fill('\u0000')
            }
        }
        // A passing error is tried again later; the status shows only what finally happened.
        if (step.transient && attempt + 1 < MAX_ATTEMPTS) return AutoBackupRun.Retry
        record(step)
        return AutoBackupRun.Done
    }

    private suspend fun backUp(uri: String, password: CharArray, keep: Int): Step {
        val folder = folders(uri)
        var file: NewBackupFile? = null
        @Suppress("TooGenericExceptionCaught") // Anything that stops the backup is reported, never thrown at WorkManager.
        return try {
            // Lists first, so a folder Locus can't open any more is found before anything is made. An earlier run's
            // noted file is settled before a new one is noted.
            unfinished.settle(folder, uri, folder.names(), password)
            // A name nothing in the folder has (a clock set back, two runs in one second): what is there is never the
            // file this run writes, so it can't be deleted as this run's leftover (#855).
            val name = freeName(folder.names().toSet())
            // Named before the file exists: if the process dies, the next run checks it and deletes it unless it's whole.
            store.update { it.copy(writing = name, writingIn = uri) }
            val created = folder.create(name).also { file = it }
            val keysRead = writer.write(created::output, password)
            file = null
            whole = true
            // Recorded in the same update that clears the note: a kill between the two can't lose it.
            store.update { it.copy(writing = null, writingIn = null, checking = null).withRecorded(uri, listOf(name)) }
            prune(folder, uri, keep, name)
            Step(AutoBackupOutcome.Success, keysRead = keysRead)
        } catch (e: CancellationException) {
            // WorkManager stopped the job (the phone was unplugged or woke up): no half-written file is left.
            withContext(NonCancellable) { file?.let { discard(it) } }
            throw e
        } catch (e: Exception) {
            file?.let { discard(it) }
            failure(e)
        }
    }

    private suspend fun discard(file: NewBackupFile) {
        // Still named in the store if it couldn't be deleted now: the next run tries again.
        if (runCatching { file.discard() }.isSuccess) store.update { it.copy(writing = null, writingIn = null) }
    }

    /** The name for a backup made now; a second later for each one in [taken]. */
    private fun freeName(taken: Set<String>): String =
        generateSequence(clock()) { it + MILLIS_PER_SECOND }.map(::autoBackupName).first { it !in taken }

    /** Deletes this install's oldest backups in [uri] beyond [keep]; a name leaves the record only once it's gone. */
    private suspend fun prune(folder: BackupFolder, uri: String, keep: Int, written: String) {
        val names = runCatching { folder.names() }.getOrNull() ?: return
        ownRetentionVictims(names, store.current().recordedIn(uri), keep, written).forEach { victim ->
            // A delete that failed stays recorded: the next run tries it again.
            if (runCatching { folder.delete(victim) }.isSuccess) store.update { it.withoutRecorded(uri, victim) }
        }
    }

    private fun failure(e: Exception): Step = when (e) {
        is FolderLostException -> Step(AutoBackupOutcome.FolderLost)
        is IOException -> Step(AutoBackupOutcome.Failed, describe(e), transient = true)
        else -> Step(AutoBackupOutcome.Failed, describe(e))
    }

    private suspend fun record(step: Step) {
        val now = clock()
        val before = store.current()
        store.update {
            it.copy(
                lastRunAt = now,
                lastOutcome = step.outcome,
                lastMessage = step.message,
                // About the last backup made: a run that made none leaves it.
                lastKeysUnread = if (step.outcome == AutoBackupOutcome.Success) !step.keysRead else it.lastKeysUnread,
                lastSuccessAt = if (step.outcome == AutoBackupOutcome.Success) now else it.lastSuccessAt,
            )
        }
        if (step.outcome == AutoBackupOutcome.Success) alerts.clear() else if (!toldToday(before, step, now)) alerts.failed(step.outcome, step.message)
        // Without a readable password every run would fail and notify again: stop until it's entered again.
        if (step.outcome == AutoBackupOutcome.KeyLost || step.outcome == AutoBackupOutcome.PasswordNeeded) stopSchedule()
    }

    /** Android starts a job stopped for time again and again: one notice a day is enough. */
    private fun toldToday(before: AutoBackupSettings, step: Step, now: Long): Boolean =
        step.outcome == AutoBackupOutcome.OutOfTime && before.lastOutcome == step.outcome && before.lastRunAt?.let { it / MILLIS_PER_DAY } == now / MILLIS_PER_DAY

    companion object {
        const val MAX_ATTEMPTS = 3
        private const val MILLIS_PER_DAY = 86_400_000L
        private const val MILLIS_PER_SECOND = 1000L

        private fun describe(e: Throwable) = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }
}

/** Exactly the names automatic backups get: `locus-auto-20260131-021500.locusbackup`. */
val AUTO_BACKUP_NAME = Regex("""locus-auto-\d{8}-\d{6}\.locusbackup""")

private val NAME_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC)

/** The file name for an automatic backup made at [at]; UTC, so names sort in the order they were made. */
fun autoBackupName(at: Long): String = "locus-auto-${NAME_TIME.format(Instant.ofEpochMilli(at))}.locusbackup"

/**
 * Which of [names] to delete so that [keep] automatic backups remain: only names that match
 * [AUTO_BACKUP_NAME] exactly count, oldest first (the time in the name sorts). Manual backups and
 * every other file are never chosen. [written], the backup just made, is never chosen either, and
 * counts among the kept ones even when other names sort after it (a file dated in the future by a
 * wrong clock).
 */
fun retentionVictims(names: List<String>, keep: Int, written: String? = null): List<String> {
    val ours = names.filter { AUTO_BACKUP_NAME.matches(it) }.distinct().sortedDescending()
    if (written == null || written !in ours) return ours.drop(keep.coerceAtLeast(1))
    return (ours - written).drop(keep.coerceAtLeast(1) - 1)
}
