package dev.locus.core.data.backup

import dev.locus.core.datastore.AutoBackupStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Whether Home may still remind the user to back up (docs/design/backup.md, "The reminder on Home"). Kept beside the
 * automatic backups' settings, which no backup carries.
 */
class BackupReminder @Inject constructor(private val store: AutoBackupStore) {
    /** False for good once a backup worked, automatic ones were turned on, one was restored, or it was dismissed. */
    val open: Flow<Boolean> = store.settings.map { it.mayRemind }.catch { emit(false) }.distinctUntilChanged()

    /**
     * Ends it for good. Never throws, and a cancel doesn't stop it: what it follows (a saved backup, a confirmed
     * restore) has already worked, and at worst the reminder shows once more.
     */
    suspend fun close() = withContext(NonCancellable) {
        runCatching { store.update { if (it.reminderClosed) it else it.copy(reminderClosed = true) } }
        Unit
    }
}
