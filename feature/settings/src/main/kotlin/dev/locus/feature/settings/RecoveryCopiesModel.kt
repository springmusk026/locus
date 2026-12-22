package dev.locus.feature.settings

import android.net.Uri
import dev.locus.core.data.backup.RecoveryCopy
import dev.locus.core.designsystem.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Settings → Backup & restore's kept copies: earlier backups Locus kept because they couldn't be put back into the
 * picked file after a manual backup failed (docs/design/backup.md, "Saving a backup").
 */
data class RecoveryUiState(
    /** Newest first. Empty: the section isn't shown (unless [result] still has something to say). */
    val copies: List<RecoveryCopy> = emptyList(),
    /** A save or delete is running: the buttons are off until it ends. */
    val working: RecoveryWork? = null,
    /** Delete was pressed for this copy; the confirm sheet is open. */
    val confirmDelete: RecoveryCopy? = null,
    /** The last save's or delete's outcome. */
    val result: BackupResult? = null,
) {
    val busy: Boolean get() = working != null
}

/** What [RecoveryUiState.working] is doing, and to which copy. */
data class RecoveryWork(val copy: RecoveryCopy, val deleting: Boolean)

/** [BackupViewModel]'s part for the kept copies; [update] changes its [RecoveryUiState] in the screen's state. */
internal class RecoveryCopiesModel(
    private val scope: CoroutineScope,
    private val actions: BackupActions,
    private val current: () -> RecoveryUiState,
    private val update: ((RecoveryUiState) -> RecoveryUiState) -> Unit,
) {
    fun start() {
        scope.launch {
            runCatching { actions.recoveryCopies().collect { copies -> update { it.copy(copies = copies) } } }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Any failure is said; the copy is kept whatever it was.
    fun save(copy: RecoveryCopy, target: Uri?) {
        if (target == null || current().busy) return
        update { it.copy(working = RecoveryWork(copy, deleting = false), result = null) }
        scope.launch {
            val result = try {
                actions.saveRecoveryCopy(copy, target)
                BackupResult(UiText.Res(R.string.settings_backup_recovery_saved), failed = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                BackupResult(UiText.Res(R.string.settings_backup_recovery_save_failed), failed = true)
            }
            update { it.copy(working = null, result = result) }
        }
    }

    fun askDelete(copy: RecoveryCopy) = update { if (it.busy) it else it.copy(confirmDelete = copy) }

    fun cancelDelete() = update { it.copy(confirmDelete = null) }

    @Suppress("TooGenericExceptionCaught")
    fun confirmDelete() {
        val state = current()
        val doomed = state.confirmDelete?.takeIf { !state.busy } ?: return
        update { it.copy(confirmDelete = null, working = RecoveryWork(doomed, deleting = true), result = null) }
        scope.launch {
            val deleted = try {
                actions.deleteRecoveryCopy(doomed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            val result = if (deleted) {
                BackupResult(UiText.Res(R.string.settings_backup_recovery_deleted), failed = false)
            } else {
                BackupResult(UiText.Res(R.string.settings_backup_recovery_delete_failed), failed = true)
            }
            update { it.copy(working = null, result = result) }
        }
    }

    fun dismissResult() = update { it.copy(result = null) }
}
