package dev.locus.core.data.backup

import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.valuesOrThrow
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/**
 * The part of a backup without keys and passwords (every automatic backup too) that cleans what it copies (#847): the
 * database snapshot ([SnapshotCleaner]) and the files ([BackupCleaning]). A backup with the keys never comes here.
 */
internal object NoKeysBackup {
    /**
     * The [database] to back up (the snapshot itself when nothing in it changed), and the [cleaning] for the files.
     * [keysRead] false: the saved keys couldn't be read, so only the patterns took keys out.
     */
    class Prepared(val database: File, val cleaning: BackupCleaning, val keysRead: Boolean)

    /** Cleans [snapshot]. A vault that can't be read doesn't stop the backup, which may be how its owner saves the rest. */
    suspend fun prepare(snapshot: File, scratch: File, secrets: SecretStore): Prepared {
        val read = runCatchingCancellable { secrets.valuesOrThrow() }.getOrNull()
        val values = read.orEmpty()
        val context = currentCoroutineContext()
        val cleaned = SnapshotCleaner(values, check = { context.ensureActive() }).clean(snapshot).file
        return Prepared(cleaned, BackupCleaning.create(values, File(scratch, COPIES)) { context.ensureActive() }, keysRead = read != null)
    }

    /** Under the backup's scratch folder: the cleaned copies of files, deleted with it. */
    private const val COPIES = "copies"
}
