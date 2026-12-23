package dev.locus.core.data.backup

import dev.locus.core.datastore.SecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/**
 * The part of a backup without keys and passwords (every automatic backup too) that cleans what it copies (#847): the
 * database snapshot ([SnapshotCleaner]) and the files ([BackupCleaning]). A backup with the keys never comes here.
 */
internal object NoKeysBackup {
    /** The cleaned snapshot to back up (the snapshot itself when nothing in it changed), and the cleaning for the files. */
    suspend fun prepare(snapshot: File, scratch: File, secrets: SecretStore): Pair<File, BackupCleaning> {
        val values = values(secrets)
        val context = currentCoroutineContext()
        val cleaned = SnapshotCleaner(values, check = { context.ensureActive() }).clean(snapshot).file
        return cleaned to BackupCleaning.create(values, File(scratch, COPIES)) { context.ensureActive() }
    }

    /** The vault's values to take out; none when the vault can't be read now, and the patterns still run. */
    private suspend fun values(secrets: SecretStore): Collection<String> = try {
        secrets.valuesForScrubbing()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        emptyList()
    }

    /** Under the backup's scratch folder: the cleaned copies of files, deleted with it. */
    private const val COPIES = "copies"
}
