package dev.locus.core.data.backup

import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.model.AutoBackupSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/** Keeping and giving up access to the backup folder (SAF grants in the app). */
interface BackupFolderAccess {
    /** Keeps access to [uri] and returns its name to show, or null if access can't be kept. */
    fun take(uri: String): String?

    fun release(uri: String)
}

/**
 * Settings → Backup & restore → Automatic backups (docs/design/backup.md): turning them on with a
 * password and a folder, the schedule, and what the screen shows. The job itself is [AutoBackupRunner].
 */
class AutoBackups(
    private val store: AutoBackupStore,
    private val password: AutoBackupPassword,
    private val work: AutoBackupWork,
    private val access: BackupFolderAccess,
    private val alerts: AutoBackupAlerts,
) {
    val settings: Flow<AutoBackupSettings> get() = store.settings
    val running: Flow<Boolean> get() = work.running

    /** At start: the schedule follows the setting. */
    suspend fun start() {
        val s = store.current()
        if (s.configured) work.schedule(s.everyDays) else work.cancel()
    }

    /**
     * Turns automatic backups on with [newPassword] (wiped here) and the folder [uri] the user just
     * picked. False, and still off, if the folder's access can't be kept.
     */
    suspend fun turnOn(newPassword: CharArray, uri: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val name = takeFolder(uri) ?: return@withContext false
            password.save(newPassword)
            val s = store.update { it.copy(enabled = true, folderUri = uri, folderName = name, lastOutcome = null, lastMessage = null) }
            alerts.clear()
            work.schedule(s.everyDays)
            true
        } finally {
            newPassword.fill('\u0000')
        }
    }

    /** Off: the schedule is cancelled and the saved password forgotten. The folder is remembered for next time. */
    suspend fun turnOff() = withContext(Dispatchers.IO) {
        work.cancel()
        password.clear()
        store.update { it.copy(enabled = false, lastOutcome = null, lastMessage = null) }
        alerts.clear()
    }

    suspend fun setEveryDays(days: Int) {
        val s = store.update { it.copy(everyDays = if (days >= AutoBackupSettings.WEEKLY) AutoBackupSettings.WEEKLY else AutoBackupSettings.DAILY) }
        if (s.configured) work.schedule(s.everyDays)
    }

    suspend fun setKeep(keep: Int) {
        store.update { it.copy(keep = keep.coerceAtLeast(1)) }
    }

    /** A new folder (or the same one picked again after access was lost). False if its access can't be kept. */
    suspend fun changeFolder(uri: String): Boolean = withContext(Dispatchers.IO) {
        val name = takeFolder(uri) ?: return@withContext false
        store.update { it.copy(folderUri = uri, folderName = name, lastOutcome = it.lastOutcome.clearedBy(AutoBackupOutcome.FolderLost)) }
        alerts.clear()
        true
    }

    /** A new password (changed, or entered again after the old one couldn't be read). [newPassword] is wiped here. */
    suspend fun changePassword(newPassword: CharArray) = withContext(Dispatchers.IO) {
        try {
            password.save(newPassword)
        } finally {
            newPassword.fill('\u0000')
        }
        store.update {
            it.copy(lastOutcome = it.lastOutcome.clearedBy(AutoBackupOutcome.KeyLost).clearedBy(AutoBackupOutcome.PasswordNeeded))
        }
        alerts.clear()
    }

    fun runNow() = work.runNow()

    private suspend fun takeFolder(uri: String): String? {
        val name = access.take(uri) ?: return null
        val old = store.current().folderUri
        if (old != null && old != uri) access.release(old)
        return name
    }

    private fun AutoBackupOutcome?.clearedBy(fixed: AutoBackupOutcome) = if (this == fixed) null else this
}
