package dev.locus.feature.settings

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.backup.AutoBackups
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.model.AutoBackupSettings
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
    val running: Boolean = false,
    /** The folder just picked couldn't be kept (the provider refused a lasting grant). */
    val folderRefused: Boolean = false,
)

/**
 * Automatic backups' settings. The password typed in the sheet is held here as a [CharArray] only
 * between the sheet and the folder picker, never in saved state, and wiped once it's saved or the
 * setup is abandoned (docs/design/backup.md, "The password in memory").
 */
@HiltViewModel
class AutoBackupViewModel @Inject constructor(private val autoBackups: AutoBackups) : ViewModel() {
    private val folderRefused = MutableStateFlow(false)

    val state: StateFlow<AutoBackupUiState> = combine(autoBackups.settings, autoBackups.running, folderRefused) { s, running, refused ->
        AutoBackupUiState(
            enabled = s.enabled,
            everyDays = s.everyDays,
            keep = s.keep,
            folderName = s.folderName,
            lastRunAt = s.lastRunAt,
            lastOutcome = s.lastOutcome,
            lastMessage = s.lastMessage,
            running = running,
            folderRefused = refused,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), AutoBackupUiState())

    /** The password sheet's fields, kept out of saved state ([BackupPasswordFields]). */
    val passwords = BackupPasswordFields()

    /** Turning on: the password from the sheet, waiting for the folder picker. */
    private var pendingPassword: CharArray? = null

    /** The sheet's password while turning on; the screen opens the folder picker next. */
    fun setupPassword(password: String) {
        pendingPassword?.fill('\u0000')
        pendingPassword = password.toCharArray()
        passwords.clear()
    }

    /** The folder picker's answer: finishes turning on if a password waits, else changes the folder. */
    fun pickedFolder(uri: Uri?) {
        val password = pendingPassword
        pendingPassword = null
        if (uri == null) {
            password?.fill('\u0000')
            return
        }
        viewModelScope.launch {
            val kept = if (password != null) autoBackups.turnOn(password, uri.toString()) else autoBackups.changeFolder(uri.toString())
            folderRefused.value = !kept
        }
    }

    /** A new password from the sheet: changed, or entered again after the saved one was lost. */
    fun changePassword(password: String) {
        val chars = password.toCharArray()
        passwords.clear()
        viewModelScope.launch { autoBackups.changePassword(chars) }
    }

    fun turnOff() {
        pendingPassword?.fill('\u0000')
        pendingPassword = null
        viewModelScope.launch { autoBackups.turnOff() }
    }

    fun setEveryDays(days: Int) {
        viewModelScope.launch { autoBackups.setEveryDays(days) }
    }

    fun setKeep(keep: Int) {
        viewModelScope.launch { autoBackups.setKeep(keep) }
    }

    fun backUpNow() = autoBackups.runNow()

    fun dismissFolderRefused() {
        folderRefused.value = false
    }

    /** The sheet was closed without a password. */
    fun cancelPassword() {
        passwords.clear()
    }

    override fun onCleared() {
        passwords.clear()
        pendingPassword?.fill('\u0000')
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
