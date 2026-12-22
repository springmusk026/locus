package dev.locus.feature.settings

import android.net.Uri
import dev.locus.core.data.backup.RecoveryCopy
import dev.locus.core.data.backup.RecoveryCopyMissingException
import dev.locus.core.data.backup.RecoveryCopyNotSavedException
import dev.locus.core.data.backup.RecoveryCopyTargetNotEmptyException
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

/** What the kept-copies section can do; [None] for screenshots and pages that don't act. */
internal class RecoveryActions(
    /** Opens the system's save dialog for the copy. */
    val onSave: (RecoveryCopy) -> Unit = {},
    /** Asks before deleting the copy. */
    val onDelete: (RecoveryCopy) -> Unit = {},
    val onDismissResult: () -> Unit = {},
) {
    companion object {
        val None = RecoveryActions()
    }
}

/** What [RecoveryUiState.working] is doing, and to which copy ([RecoveryCopy.name]). */
data class RecoveryWork(val name: String, val deleting: Boolean)

/** [BackupViewModel]'s part for the kept copies; [update] changes its [RecoveryUiState] in the screen's state. */
internal class RecoveryCopiesModel(
    private val scope: CoroutineScope,
    private val actions: BackupActions,
    private val current: () -> RecoveryUiState,
    private val update: ((RecoveryUiState) -> RecoveryUiState) -> Unit,
) {
    /**
     * Follows the manager's list. Leaving the screen cancels it as it should; a list that can't be read leaves the
     * section as it was (the rest of the page still works) instead of ending the screen.
     */
    @Suppress("TooGenericExceptionCaught")
    fun start() {
        scope.launch {
            try {
                actions.recoveryCopies().collect { copies -> update { it.copy(copies = copies) } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Nothing to show: the copies stay on disk, and the list is read again next time the page opens.
            }
        }
    }

    /**
     * The save dialog for the copy called [name] closed with [target] (null: cancelled, nothing happens). By name, not
     * from [RecoveryUiState.copies]: when Locus was closed while the dialog was open, the answer comes before the list
     * is read again. A null [name] (the dialog's copy wasn't remembered) still goes to the manager, which refuses it
     * and removes the empty file the dialog made, and the user is told.
     */
    @Suppress("TooGenericExceptionCaught") // Any failure is said; the copy is kept whatever it was.
    fun save(name: String?, target: Uri?) {
        if (target == null || current().busy) return
        val copyName = name.orEmpty()
        update { it.copy(working = RecoveryWork(copyName, deleting = false), result = null) }
        scope.launch {
            val result = try {
                actions.saveRecoveryCopy(copyName, target)
                BackupResult(UiText.Res(R.string.settings_backup_recovery_saved), failed = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                BackupResult(UiText.Res(saveFailure(e)), failed = true)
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
        update { it.copy(confirmDelete = null, working = RecoveryWork(doomed.name, deleting = true), result = null) }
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

/** Why a save of a kept copy failed, in words: what became of the file the user picked decides which. */
private fun saveFailure(e: Exception): Int = when (e) {
    is RecoveryCopyMissingException -> R.string.settings_backup_recovery_save_missing
    // The picked file already held something: it was left alone, as only a new file is written to.
    is RecoveryCopyTargetNotEmptyException -> R.string.settings_backup_recovery_save_not_empty
    // Writing started and the file isn't the whole copy; it is deleted if it can be.
    is RecoveryCopyNotSavedException -> R.string.settings_backup_recovery_save_failed
    // Refused before anything was written (the provider couldn't open the file).
    else -> R.string.settings_backup_recovery_save_not_written
}
