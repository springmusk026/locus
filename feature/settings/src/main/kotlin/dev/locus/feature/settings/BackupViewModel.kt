package dev.locus.feature.settings

import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.backup.BackupError
import dev.locus.core.data.backup.BackupEstimate
import dev.locus.core.data.backup.BackupException
import dev.locus.core.data.backup.BackupManager
import dev.locus.core.data.backup.BackupManifest
import dev.locus.core.data.backup.BackupNotRestoredException
import dev.locus.core.data.backup.BackupOptions
import dev.locus.core.data.backup.BackupTempSpaceException
import dev.locus.core.data.backup.RecoveryCopy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject
import android.content.res.Resources
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.SettingsDestination
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

/** Long work in progress: what it is, and bytes done of the total (total 0 while unknown). */
data class BackupProgress(val label: UiText, val done: Long = 0, val total: Long = 0)

/**
 * A backup's outcome: what to say, whether it failed, and the Settings page that helps, if one does. [caution]: it
 * worked, with something to know about it.
 */
data class BackupResult(val text: UiText, val failed: Boolean, val link: SettingsDestination? = null, val caution: Boolean = false)

/** Where a restore is. Each step after [Idle] shows in one sheet. */
sealed interface RestoreStep {
    data object Idle : RestoreStep
    data class Password(
        val uri: Uri,
        val error: UiText? = null,
        /** The file can't be a backup at all; there's no point asking for a password. */
        val unreadable: Boolean = false,
        /** The phone hasn't room to unpack it: how much it needs. The error then says it in words. */
        val noSpace: SpaceNeeded? = null,
    ) : RestoreStep
    data class Verifying(val progress: BackupProgress) : RestoreStep
    data class Preview(
        val manifest: BackupManifest,
        val error: UiText? = null,
        /** Not enough room to restore: Restore stays off until there is. */
        val noSpace: SpaceNeeded? = null,
        /** "Also restore these permissions": what the backup allows without asking ([BackupManifest.permissions]). Off until the user turns it on. */
        val withPermissions: Boolean = false,
    ) : RestoreStep
    data object Restoring : RestoreStep
}

/** A restore that doesn't fit: the room it needs and what's free, in bytes. */
data class SpaceNeeded(val neededBytes: Long, val freeBytes: Long) {
    /** How much to free before it fits. */
    val shortBytes: Long get() = (neededBytes - freeBytes).coerceAtLeast(0)
}

/** What the restore sheet says about [need]: how much it needs, what's free, and how much to free. */
internal fun noSpaceText(res: Resources, need: SpaceNeeded): String {
    val locale = res.configuration.locales[0]
    return res.getString(
        R.string.settings_backup_no_space_text,
        formatBytes(need.neededBytes, locale),
        formatBytes(need.freeBytes, locale),
        formatBytes(need.shortBytes, locale),
    )
}

private fun Exception.spaceNeeded(): SpaceNeeded? {
    val e = this as? BackupException ?: return null
    if (e.error != BackupError.NoSpace) return null
    return SpaceNeeded(e.neededBytes ?: return null, e.freeBytes ?: 0)
}

data class BackupUiState(
    val estimate: BackupEstimate? = null,
    /** The sizes are still being worked out (they can take a few seconds for a large workspace). */
    val estimating: Boolean = true,
    val includeWorkspace: Boolean = false,
    /** Off by default: keys and tokens only go into a backup when the user turns this on. */
    val includeVault: Boolean = false,
    val backupProgress: BackupProgress? = null,
    /** The last backup's outcome: a message and whether it failed. */
    val result: BackupResult? = null,
    val restore: RestoreStep = RestoreStep.Idle,
    val runActive: Boolean = false,
    /** Earlier backups kept after a failed manual backup couldn't put them back (docs/design/backup.md). */
    val recovery: RecoveryUiState = RecoveryUiState(),
)

/**
 * The backup and restore password fields while they're typed. Held by [BackupViewModel], so turning the phone
 * keeps them, but never in saved state: the system's saved-state Bundle outlives the process, and this password
 * opens everything in a backup, the keys too. Emptied as soon as the password is taken, and when the sheet closes.
 */
@Stable
class BackupPasswordFields {
    var password by mutableStateOf("")
    var again by mutableStateOf("")
    var restore by mutableStateOf("")

    val isEmpty: Boolean get() = password.isEmpty() && again.isEmpty() && restore.isEmpty()

    fun clear() {
        password = ""
        again = ""
        restore = ""
    }
}

/** What [BackupViewModel] asks of [BackupManager]; a seam so the screen's logic runs in JVM tests. */
internal interface BackupActions {
    val runActiveFlow: Flow<Boolean>
    suspend fun estimate(): BackupEstimate
    suspend fun backup(target: Uri, password: CharArray, options: BackupOptions, onProgress: (Long, Long) -> Unit): BackupManifest
    suspend fun inspect(uri: Uri)
    suspend fun verify(uri: Uri, password: CharArray, onProgress: (Long, Long) -> Unit): BackupManifest
    suspend fun restoreAndRestart(withPermissions: Boolean)
    fun discardVerified()
    fun recoveryCopies(): Flow<List<RecoveryCopy>>
    suspend fun saveRecoveryCopy(name: String, target: Uri)
    suspend fun deleteRecoveryCopy(copy: RecoveryCopy): Boolean
}

private class ManagerActions(private val manager: BackupManager) : BackupActions {
    override val runActiveFlow: Flow<Boolean> get() = manager.runActiveFlow
    override suspend fun estimate() = manager.estimate()
    override suspend fun backup(target: Uri, password: CharArray, options: BackupOptions, onProgress: (Long, Long) -> Unit) =
        manager.backup(target, password, options, onProgress)
    override suspend fun inspect(uri: Uri) {
        manager.inspect(uri)
    }
    override suspend fun verify(uri: Uri, password: CharArray, onProgress: (Long, Long) -> Unit) = manager.verify(uri, password, onProgress)
    override suspend fun restoreAndRestart(withPermissions: Boolean) = manager.restoreAndRestart(withPermissions)
    override fun discardVerified() = manager.discardVerified()
    override fun recoveryCopies() = manager.recoveryCopies()
    override suspend fun saveRecoveryCopy(name: String, target: Uri) = manager.saveRecoveryCopy(name, target)
    override suspend fun deleteRecoveryCopy(copy: RecoveryCopy) = manager.deleteRecoveryCopy(copy)
}

@HiltViewModel
class BackupViewModel internal constructor(private val manager: BackupActions) : ViewModel() {
    @Inject constructor(manager: BackupManager) : this(ManagerActions(manager))

    private val _state = MutableStateFlow(BackupUiState())
    val state: StateFlow<BackupUiState> = _state.asStateFlow()

    /** What the password sheets hold while they're open (see [BackupPasswordFields]). */
    val passwords = BackupPasswordFields()

    /** Saving and deleting the kept copies of earlier backups. */
    private val recovery = RecoveryCopiesModel(viewModelScope, manager, { _state.value.recovery }) { change -> _state.update { it.copy(recovery = change(it.recovery)) } }

    /** Held between the password sheet and the system's save dialog, then wiped. */
    private var pendingPassword: CharArray? = null
    private var job: Job? = null

    init {
        viewModelScope.launch {
            val estimate = runCatching { manager.estimate() }.getOrNull()
            _state.update { it.copy(estimate = estimate, estimating = false) }
        }
        viewModelScope.launch { manager.runActiveFlow.collect { active -> _state.update { it.copy(runActive = active) } } }
        recovery.start()
    }

    /**
     * The save dialog for the kept copy called [name] ([RecoveryCopy.name]) closed: [target] is the file picked, or null
     * when it was cancelled (nothing happens). Works before the list has loaded ([RecoveryCopiesModel.save]).
     */
    fun saveRecoveryCopy(name: String?, target: Uri?) = recovery.save(name, target)

    /** Delete was pressed: asks first ([RecoveryUiState.confirmDelete]). */
    fun askDeleteRecoveryCopy(copy: RecoveryCopy) = recovery.askDelete(copy)
    fun confirmDeleteRecoveryCopy() = recovery.confirmDelete()
    fun cancelDeleteRecoveryCopy() = recovery.cancelDelete()
    fun dismissRecoveryResult() = recovery.dismissResult()

    fun setIncludeWorkspace(on: Boolean) = _state.update { it.copy(includeWorkspace = on) }
    fun setIncludeVault(on: Boolean) = _state.update { it.copy(includeVault = on) }
    fun dismissResult() = _state.update { it.copy(result = null) }

    /** The password is set; the screen opens the save dialog next. The sheet's fields are emptied. */
    fun setBackupPassword(password: String) {
        pendingPassword?.fill('\u0000')
        pendingPassword = password.toCharArray()
        passwords.clear()
    }

    fun backup(target: Uri?) {
        val password = pendingPassword
        pendingPassword = null
        if (password == null) {
            // Locus was closed while the save dialog was open: the password went with it, as it should.
            if (target != null) _state.update { it.copy(result = BackupResult(UiText.Res(R.string.settings_backup_password_gone), failed = true)) }
            return
        }
        if (target == null) return password.fill('\u0000')
        val options = BackupOptions(includeWorkspace = state.value.includeWorkspace, includeVault = state.value.includeVault)
        job = viewModelScope.launch {
            _state.update { it.copy(backupProgress = BackupProgress(UiText.Res(R.string.settings_backup_progress_backing_up)), result = null) }
            val outcome = try {
                val manifest = manager.backup(target, password, options) { done, total ->
                    _state.update { it.copy(backupProgress = BackupProgress(UiText.Res(R.string.settings_backup_progress_backing_up), done, total)) }
                }
                savedResult(manifest, options)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                backupFailure(e)
            } finally {
                password.fill('\u0000')
            }
            _state.update { it.copy(backupProgress = null, result = outcome) }
        }
    }

    /**
     * Stops the backup and says so once it has stopped: the copy into the chosen file isn't cancelled, so the progress
     * stays (and a second backup can't start against the same file) until the job is over. A backup that finished
     * before the cancel took effect keeps its own result.
     */
    fun cancelBackup() {
        val running = job ?: return
        viewModelScope.launch {
            running.cancelAndJoin()
            _state.update {
                if (it.backupProgress == null) it else it.copy(backupProgress = null, result = BackupResult(UiText.Res(R.string.settings_backup_cancelled), failed = true))
            }
        }
    }

    /** The user picked a file to restore. */
    fun pickedRestoreFile(uri: Uri?) {
        if (uri == null) return
        viewModelScope.launch {
            val error = try {
                manager.inspect(uri)
                null
            } catch (e: Exception) {
                message(e)
            }
            _state.update { it.copy(restore = RestoreStep.Password(uri, error, unreadable = error != null)) }
        }
    }

    fun unlock(password: String) {
        val step = state.value.restore as? RestoreStep.Password ?: return
        val chars = password.toCharArray()
        // Out of the field at once: a wrong password is typed again, as on a sign-in screen.
        passwords.clear()
        job = viewModelScope.launch {
            _state.update { it.copy(restore = RestoreStep.Verifying(BackupProgress(UiText.Res(R.string.settings_backup_progress_checking)))) }
            val next = try {
                RestoreStep.Preview(
                    manager.verify(step.uri, chars) { done, total ->
                        _state.update { s -> if (s.restore is RestoreStep.Verifying) s.copy(restore = RestoreStep.Verifying(BackupProgress(UiText.Res(R.string.settings_backup_progress_checking), done, total))) else s }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                step.copy(error = message(e), noSpace = e.spaceNeeded())
            } finally {
                chars.fill('\u0000')
            }
            _state.update { it.copy(restore = next) }
        }
    }

    /** The preview's switch. */
    fun setWithPermissions(on: Boolean) = _state.update {
        val step = it.restore as? RestoreStep.Preview ?: return@update it
        it.copy(restore = step.copy(withPermissions = on))
    }

    fun confirmRestore() {
        val step = state.value.restore as? RestoreStep.Preview ?: return
        viewModelScope.launch {
            _state.update { it.copy(restore = RestoreStep.Restoring) }
            try {
                manager.restoreAndRestart(step.withPermissions) // Ends the process on success.
            } catch (e: Exception) {
                _state.update { it.copy(restore = step.copy(error = message(e), noSpace = e.spaceNeeded())) }
            }
        }
    }

    fun closeRestore() {
        passwords.clear()
        job?.cancel()
        manager.discardVerified()
        _state.update { it.copy(restore = RestoreStep.Idle) }
    }

    override fun onCleared() {
        passwords.clear()
        pendingPassword?.fill('\u0000')
        if (state.value.restore !is RestoreStep.Restoring) manager.discardVerified()
    }

    private fun message(e: Exception): UiText {
        val error = (e as? BackupException)?.error
        return when {
            error != null -> UiText.Res(errorText(error))
            // The system's own reason, as it gave it.
            e is IOException -> UiText.Res(R.string.settings_backup_error_read, e.message?.let(UiText::Plain) ?: UiText.Res(R.string.settings_backup_error_unknown))
            else -> UiText.Plain(e.message ?: e.javaClass.simpleName)
        }
    }
}

/** What a finished backup says: its size, and whether it has the keys or couldn't be checked for them. */
private fun savedResult(manifest: BackupManifest, options: BackupOptions): BackupResult {
    val text = when {
        options.includeVault -> R.string.settings_backup_saved_with_keys
        manifest.keysRead -> R.string.settings_backup_saved
        else -> R.string.settings_backup_saved_unchecked
    }
    return BackupResult(UiText.Res(text, formatBytes(manifest.sections.sumOf { it.bytes })), failed = false, caution = !manifest.keysRead)
}

/** What the user is told for [error]. */
private fun errorText(error: BackupError): Int = when (error) {
    BackupError.NotABackup -> R.string.settings_backup_error_not_a_backup
    BackupError.WrongPassword -> R.string.settings_backup_error_wrong_password
    BackupError.Damaged -> R.string.settings_backup_error_damaged
    BackupError.DatabaseDamaged -> R.string.settings_backup_error_database_damaged
    BackupError.NewerFormat -> R.string.settings_backup_error_newer_format
    BackupError.NewerSchema -> R.string.settings_backup_error_newer_schema
    BackupError.NewerContent -> R.string.settings_backup_error_newer_content
    BackupError.RunActive -> R.string.settings_backup_error_run_active
    BackupError.NoSpace -> R.string.settings_backup_error_no_space
    BackupError.RollbackPending -> R.string.settings_backup_error_rollback_pending
}

/**
 * Why a backup failed, in words, with what to do: free space (and where to see what Locus uses), or
 * try again. The file the user chose is left as it was ([dev.locus.core.data.backup.ManualBackup]).
 */
internal fun backupFailure(e: Throwable): BackupResult {
    val causes = generateSequence(e) { it.cause }.toList()
    // The system's messages are English whatever the language: "No space left on device" (ENOSPC).
    val text = causes.mapNotNull { it.message }.joinToString(" ")
    val noSpace = "No space left" in text || "ENOSPC" in text
    return when {
        // The earlier backup in the chosen file couldn't be put back: a copy is kept inside Locus.
        causes.any { it is BackupNotRestoredException } -> BackupResult(UiText.Res(R.string.settings_backup_failed_not_restored), failed = true)
        // The phone had no room for the temporary copy the backup is written to first.
        causes.any { it is BackupTempSpaceException } ->
            BackupResult(UiText.Res(R.string.settings_backup_failed_temp_space), failed = true, link = SettingsDestination.Storage)
        // "… Settings → About & privacy → Diagnostics → Storage shows what Locus uses": a button there.
        noSpace -> BackupResult(UiText.Res(R.string.settings_backup_failed_no_space), failed = true, link = SettingsDestination.Storage)
        else -> BackupResult(UiText.Res(R.string.settings_backup_failed_write), failed = true)
    }
}

/** 1536 → "1.5 KB", 734003200 → "700 MB", with [locale]'s decimal separator. */
internal fun formatBytes(bytes: Long, locale: Locale = Locale.getDefault()): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    if (unit == 0 || value >= 100) return "${value.toLong()} ${units[unit]}"
    val number = NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 0
        maximumFractionDigits = 1
        roundingMode = RoundingMode.HALF_UP
        isGroupingUsed = false
    }
    return "${number.format(value)} ${units[unit]}"
}
