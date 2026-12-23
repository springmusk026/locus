package dev.locus.core.data.backup

import dev.locus.core.datastore.AutoBackupStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Automatic backups in [folderUri] this install has no record of, as listed at one moment. */
data class OtherBackups(val folderUri: String, val names: List<String>)

/**
 * Automatic backups already in the folder that this install didn't make, or made before it kept records
 * (docs/design/backup.md, "Taking over what is already there"). Nothing proves which phone made them, so Locus
 * never counts them by itself: Settings lists them, and only the user's confirm records them.
 */
class AutoBackupTakeOver(private val store: AutoBackupStore, private val folders: (uri: String) -> BackupFolder) {
    /** The folder's unrecorded automatic backups; null when off, without a folder, or when it can't be listed. */
    suspend fun unrecorded(): OtherBackups? = withContext(Dispatchers.IO) {
        val s = store.current()
        val uri = s.folderUri?.takeIf { s.enabled } ?: return@withContext null
        listed(uri)?.let { OtherBackups(uri, s.unrecordedIn(uri, it)) }
    }

    /**
     * Records exactly the names of [shown] (what the sheet was opened with) that are still in the folder: never a
     * file that appeared since, never the file being written. Nothing is deleted now; the next backup's retention
     * does that. Throws if the folder can't be listed.
     */
    suspend fun countToo(shown: OtherBackups) = withContext(Dispatchers.IO) {
        val there = folders(shown.folderUri).names().toSet()
        store.update { s ->
            if (s.folderUri != shown.folderUri) return@update s
            s.withRecorded(shown.folderUri, shown.names.filter { it in there && it != s.writing })
        }
    }

    @Suppress("TooGenericExceptionCaught") // A lost folder or any provider error just shows nothing extra.
    private fun listed(uri: String): List<String>? = try {
        folders(uri).names()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
