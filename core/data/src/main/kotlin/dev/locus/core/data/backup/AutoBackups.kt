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
    folders: (uri: String) -> BackupFolder,
) {
    /** Older automatic backups in the folder this install has no record of, and counting them too. */
    val takeOver = AutoBackupTakeOver(store, folders)

    val settings: Flow<AutoBackupSettings> get() = store.settings
    val running: Flow<Boolean> get() = work.running

    /** At start: the schedule follows the setting, and stays off while the password has to be entered again. */
    suspend fun start() {
        val s = store.current()
        if (s.configured && !s.needsPassword) work.schedule(s.everyDays) else work.cancel()
    }

    /**
     * Turning on, step one: [newPassword] (wiped here) is saved encrypted straight away and the setup marked
     * pending, so the folder picker's answer finishes turning on even if Locus was killed while it was open.
     * Throws if the password can't be saved; nothing is left saved then.
     */
    suspend fun beginSetup(newPassword: CharArray) = withContext(Dispatchers.IO) {
        try {
            runCatching {
                password.save(newPassword)
                store.update { it.copy(setupPending = true) }
            }.onFailure { runCatching { password.clear() } }.getOrThrow()
        } finally {
            newPassword.fill('\u0000')
        }
    }

    /**
     * The folder picker answered. During setup: [uri] finishes turning on, null (cancelled) forgets the saved
     * password. Otherwise [uri] is a new folder. False if the folder's access can't be kept (setup stays pending,
     * so the user can pick another).
     */
    suspend fun pickedFolder(uri: String?): Boolean = withContext(Dispatchers.IO) {
        val setup = store.current().setupPending
        when {
            uri == null -> {
                if (setup) {
                    password.clear()
                    store.update { it.copy(setupPending = false) }
                }
                true
            }
            setup -> finishSetup(uri)
            else -> changeFolder(uri)
        }
    }

    private suspend fun finishSetup(uri: String): Boolean {
        val name = access.take(uri) ?: return false
        val old = store.current().folderUri
        val s = runCatching {
            store.update { it.copy(enabled = true, setupPending = false, folderUri = uri, folderName = name, lastOutcome = null, lastMessage = null) }
        }.onFailure {
            // Nothing half-enabled: the new grant goes, the old settings stay.
            if (uri != old) access.release(uri)
        }.getOrThrow()
        // The old folder's grant only once the new one is stored.
        if (old != null && old != uri) access.release(old)
        alerts.clear()
        work.schedule(s.everyDays)
        return true
    }

    /**
     * Off: the schedule is cancelled and the saved password forgotten. The folder and what this install recorded in
     * it are remembered for next time.
     */
    suspend fun turnOff() = withContext(Dispatchers.IO) {
        work.cancel()
        password.clear()
        store.update { it.copy(enabled = false, setupPending = false, lastOutcome = null, lastMessage = null) }
        alerts.clear()
    }

    suspend fun setEveryDays(days: Int) {
        val s = store.update { it.copy(everyDays = if (days >= AutoBackupSettings.WEEKLY) AutoBackupSettings.WEEKLY else AutoBackupSettings.DAILY) }
        if (s.configured && !s.needsPassword) work.schedule(s.everyDays)
    }

    suspend fun setKeep(keep: Int) {
        store.update { it.copy(keep = keep.coerceAtLeast(1)) }
    }

    /** A new folder (or the same one picked again after access was lost). False if its access can't be kept. */
    private suspend fun changeFolder(uri: String): Boolean {
        val name = access.take(uri) ?: return false
        val old = store.current().folderUri
        runCatching {
            store.update { it.copy(folderUri = uri, folderName = name, lastOutcome = it.lastOutcome.clearedBy(AutoBackupOutcome.FolderLost)) }
        }.onFailure { if (uri != old) access.release(uri) }.getOrThrow()
        if (old != null && old != uri) access.release(old)
        alerts.clear()
        return true
    }

    /**
     * A new password (changed, or entered again after the old one couldn't be read). [newPassword] is wiped here.
     * Clears a lost-key error and starts the schedule again.
     */
    suspend fun changePassword(newPassword: CharArray) = withContext(Dispatchers.IO) {
        try {
            password.save(newPassword)
        } finally {
            newPassword.fill('\u0000')
        }
        val s = store.update {
            it.copy(lastOutcome = it.lastOutcome.clearedBy(AutoBackupOutcome.KeyLost).clearedBy(AutoBackupOutcome.PasswordNeeded))
        }
        alerts.clear()
        if (s.configured) work.schedule(s.everyDays)
    }

    fun runNow() = work.runNow()

    private fun AutoBackupOutcome?.clearedBy(fixed: AutoBackupOutcome) = if (this == fixed) null else this
}
