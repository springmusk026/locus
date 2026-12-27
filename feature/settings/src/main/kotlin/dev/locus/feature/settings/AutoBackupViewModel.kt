package dev.locus.feature.settings

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.backup.AutoBackups
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.model.AutoBackupSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What Settings → Backup & restore → Automatic backups shows. */
data class AutoBackupUiState(
    val enabled: Boolean = false,
    val everyDays: Int = AutoBackupSettings.DAILY,
    val keep: Int = AutoBackupSettings.DEFAULT_KEEP,
    val folderName: String? = null,
    val lastRunAt: Long? = null,
    val lastOutcome: AutoBackupOutcome? = null,
    val lastMessage: String? = null,
    /** The last backup worked, but the saved keys couldn't be read to check it for them. */
    val lastKeysUnread: Boolean = false,
    val running: Boolean = false,
    /** The folder just picked couldn't be kept (the provider refused a lasting grant). */
    val folderRefused: Boolean = false,
    /** A change couldn't be saved (the Keystore or the disk failed); nothing was half-applied. */
    val saveFailed: Boolean = false,
    /** Locus's notifications are off, so a failure shows only here. Set by the screen. */
    val notificationsOff: Boolean = false,
    /** Automatic backups in the folder this phone has no record of: left alone by retention. */
    val otherBackups: Int = 0,
    /** The sheet that counts them too is open, for this many. */
    val askingOthers: Int? = null,
)

/**
 * Automatic backups' settings. The password typed in the sheet goes straight to [AutoBackups], which saves
 * it encrypted; it's never in saved state, and its CharArray is wiped once saved (docs/design/backup.md,
 * "The password in memory").
 */
@HiltViewModel
class AutoBackupViewModel @Inject constructor(private val autoBackups: AutoBackups) : ViewModel() {
    private val folderRefused = MutableStateFlow(false)
    private val saveFailed = MutableStateFlow(false)

    /** Older automatic backups in the folder, and the sheet that counts them too. */
    val others = AutoBackupOthers(autoBackups.takeOver, autoBackups.settings, autoBackups.running, viewModelScope) { saveFailed.value = true }

    val state: StateFlow<AutoBackupUiState> = combine(
        autoBackups.settings,
        autoBackups.running,
        combine(folderRefused, saveFailed) { refused, failed -> refused to failed },
        others.state,
    ) { s, running, (refused, failed), folder ->
        AutoBackupUiState(
            enabled = s.enabled,
            everyDays = s.everyDays,
            keep = s.keep,
            folderName = s.folderName,
            lastRunAt = s.lastRunAt,
            lastOutcome = s.lastOutcome,
            lastMessage = s.lastMessage,
            lastKeysUnread = s.lastKeysUnread,
            running = running,
            folderRefused = refused,
            saveFailed = failed,
            otherBackups = folder.listed?.names?.size ?: 0,
            askingOthers = folder.asking?.names?.size,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), AutoBackupUiState())

    /** The password sheet's fields, kept out of saved state ([BackupPasswordFields]). */
    val passwords = BackupPasswordFields()

    /** Turning on: saving the sheet's password, which the folder picker's answer waits for. */
    private var setupJob: Job? = null

    /** The setup password couldn't be saved: the folder picker's answer is ignored. */
    private var setupFailed = false

    /**
     * The sheet's password while turning on, saved encrypted right away ([AutoBackups.beginSetup]) so the folder
     * picker's answer finishes turning on even if Locus is killed meanwhile. The screen opens the picker next.
     */
    fun setupPassword(password: String) {
        val chars = password.toCharArray()
        passwords.clear()
        setupFailed = false
        setupJob = safely {
            runCatching { autoBackups.beginSetup(chars) }.onFailure { setupFailed = true }.getOrThrow()
        }
    }

    /** The folder picker's answer: finishes (or, cancelled, abandons) turning on, else changes the folder. */
    fun pickedFolder(uri: Uri?) {
        val waitFor = setupJob
        safely {
            waitFor?.join()
            if (setupFailed) {
                setupFailed = false
                // safely() cleared the banner when this started; the setup's failure must still show.
                saveFailed.value = true
                return@safely
            }
            folderRefused.value = !autoBackups.pickedFolder(uri?.toString())
        }
    }

    /** A new password from the sheet: changed, or entered again after the saved one was lost. */
    fun changePassword(password: String) {
        val chars = password.toCharArray()
        passwords.clear()
        safely { autoBackups.changePassword(chars) }
    }

    fun turnOff() {
        safely { autoBackups.turnOff() }
    }

    fun setEveryDays(days: Int) {
        safely { autoBackups.setEveryDays(days) }
    }

    fun setKeep(keep: Int) {
        safely { autoBackups.setKeep(keep) }
    }

    /** Runs [block]; a failure (a broken Keystore, a full disk) shows the error banner instead of crashing. */
    private fun safely(block: suspend () -> Unit): Job = viewModelScope.launch {
        saveFailed.value = false
        runCatching { block() }.onFailure { if (it is CancellationException) throw it else saveFailed.value = true }
    }

    fun backUpNow() = autoBackups.runNow()

    /** Closes the folder-refused and couldn't-save banners. */
    fun dismissNotices() {
        folderRefused.value = false
        saveFailed.value = false
    }

    /** The sheet was closed without a password. */
    fun cancelPassword() {
        passwords.clear()
    }

    override fun onCleared() {
        passwords.clear()
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
