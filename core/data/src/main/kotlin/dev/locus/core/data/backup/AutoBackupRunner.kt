package dev.locus.core.data.backup

import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import kotlinx.coroutines.CancellationException
import java.io.IOException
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

    /** Deletes every file called [name]. */
    fun delete(name: String)
}

/** A file [BackupFolder.create] made: written once, or thrown away if the backup didn't finish. */
interface NewBackupFile {
    fun output(): OutputStream

    fun discard()
}

/** Locus has lost its access to the backup folder (the grant was revoked, or the folder is gone). */
class FolderLostException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Writes one encrypted backup to the stream [open] gives, and closes it ([BackupManager.backup]). */
fun interface BackupWriter {
    suspend fun write(open: () -> OutputStream, password: CharArray)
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
 * number to keep are deleted. Only its own files are ever deleted ([retentionVictims]). Nothing is
 * written without the password: there is no unencrypted backup.
 */
class AutoBackupRunner(
    private val store: AutoBackupStore,
    private val password: AutoBackupPassword,
    private val writer: BackupWriter,
    private val folders: (uri: String) -> BackupFolder,
    /** A manual backup or a restore is under way, or a run that a restore would wait for. */
    private val busy: () -> Boolean,
    private val alerts: AutoBackupAlerts,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Step(val outcome: AutoBackupOutcome, val message: String? = null, val transient: Boolean = false)

    /** [attempt] counts from 0, as WorkManager's `runAttemptCount` does. */
    suspend fun run(attempt: Int = 0): AutoBackupRun {
        val settings = store.current()
        val uri = settings.folderUri
        return when {
            !settings.enabled || uri == null -> AutoBackupRun.Done
            busy() -> AutoBackupRun.Retry
            else -> attemptBackup(uri, settings.keep, attempt)
        }
    }

    private suspend fun attemptBackup(uri: String, keep: Int, attempt: Int): AutoBackupRun {
        val step = when (val loaded = password.load()) {
            AutoBackupPassword.Loaded.Missing -> Step(AutoBackupOutcome.PasswordNeeded)
            AutoBackupPassword.Loaded.KeyLost -> Step(AutoBackupOutcome.KeyLost)
            is AutoBackupPassword.Loaded.Present -> try {
                backUp(folders(uri), loaded.password, keep)
            } finally {
                loaded.password.fill('\u0000')
            }
        }
        // A passing write error is tried again later; the status shows only what finally happened.
        if (step.transient && attempt + 1 < MAX_ATTEMPTS) return AutoBackupRun.Retry
        record(step)
        return AutoBackupRun.Done
    }

    private suspend fun backUp(folder: BackupFolder, password: CharArray, keep: Int): Step {
        var file: NewBackupFile? = null
        @Suppress("TooGenericExceptionCaught") // Anything that stops the backup is reported, never thrown at WorkManager.
        return try {
            // Lists first, so a folder Locus can't open any more is found before anything is made.
            folder.names()
            val created = folder.create(autoBackupName(clock())).also { file = it }
            writer.write(created::output, password)
            file = null
            prune(folder, keep)
            Step(AutoBackupOutcome.Success)
        } catch (e: CancellationException) {
            // WorkManager stopped the job (the phone was unplugged or woke up): no half-written file is left.
            file?.let { runCatching { it.discard() } }
            throw e
        } catch (e: Exception) {
            file?.let { runCatching { it.discard() } }
            failure(e)
        }
    }

    private fun prune(folder: BackupFolder, keep: Int) {
        val names = runCatching { folder.names() }.getOrNull() ?: return
        retentionVictims(names, keep).forEach { runCatching { folder.delete(it) } }
    }

    private fun failure(e: Exception): Step = when (e) {
        is FolderLostException -> Step(AutoBackupOutcome.FolderLost)
        is IOException -> Step(AutoBackupOutcome.Failed, describe(e), transient = true)
        else -> Step(AutoBackupOutcome.Failed, describe(e))
    }

    private suspend fun record(step: Step) {
        val now = clock()
        store.update {
            it.copy(
                lastRunAt = now,
                lastOutcome = step.outcome,
                lastMessage = step.message,
                lastSuccessAt = if (step.outcome == AutoBackupOutcome.Success) now else it.lastSuccessAt,
            )
        }
        if (step.outcome == AutoBackupOutcome.Success) alerts.clear() else alerts.failed(step.outcome, step.message)
    }

    companion object {
        const val MAX_ATTEMPTS = 3

        private fun describe(e: Throwable) = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }
}

/** Exactly the names automatic backups get: `locus-auto-20260131-021500.locusbackup`. */
val AUTO_BACKUP_NAME = Regex("""locus-auto-\d{8}-\d{6}\.locusbackup""")

private val NAME_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

/** The file name for an automatic backup made at [at]; UTC, so names sort in the order they were made. */
fun autoBackupName(at: Long): String = "locus-auto-${NAME_TIME.format(Instant.ofEpochMilli(at))}.locusbackup"

/**
 * Which of [names] to delete so that [keep] automatic backups remain: only names that match
 * [AUTO_BACKUP_NAME] exactly count, oldest first (the time in the name sorts). Manual backups and
 * every other file are never chosen.
 */
fun retentionVictims(names: List<String>, keep: Int): List<String> =
    names.filter { AUTO_BACKUP_NAME.matches(it) }.distinct().sortedDescending().drop(keep.coerceAtLeast(1))
