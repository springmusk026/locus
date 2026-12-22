package dev.locus.feature.settings

import androidx.compose.runtime.Composable
import dev.locus.core.data.backup.BackupEstimate
import dev.locus.core.data.backup.RecoveryCopy
import dev.locus.core.designsystem.UiText
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/**
 * Settings → Backup & restore with earlier backups Locus kept after a failed backup couldn't put them back (#768):
 * one copy, several, saving, a failed save, and the last one deleted; then the sheet that asks before deleting.
 */
class BackupRecoveryScreenshots : ScreenshotTest() {
    private val newer = RecoveryCopy("1767312000000.locusbackup", bytes = 48_300_000, keptAt = 1_767_312_000_000)
    private val older = RecoveryCopy("1767225600000.locusbackup", bytes = 1_240_000_000, keptAt = 1_767_225_600_000)

    private fun page(recovery: RecoveryUiState) = @Composable {
        BackupSettings(
            BackupUiState(estimate = BackupEstimate(48_300_000, 1_240_000_000), recovery = recovery),
            onBack = {}, onIncludeWorkspace = {}, onIncludeVault = {}, onBackUp = {}, onCancelBackup = {}, onDismissResult = {}, onRestore = {},
        )
    }

    @Test fun one() = snap("settings-backup-recovery-one", heightDp = 1400, content = page(RecoveryUiState(listOf(newer))))

    @Test fun several() = snap("settings-backup-recovery-several", heightDp = 1500, content = page(RecoveryUiState(listOf(newer, older))))

    @Test fun saving() = snap(
        "settings-backup-recovery-saving", heightDp = 1500,
        content = page(RecoveryUiState(listOf(newer, older), working = RecoveryWork(newer.name, deleting = false))),
    )

    @Test fun saveFailed() = snap(
        "settings-backup-recovery-save-failed", heightDp = 1500,
        content = page(RecoveryUiState(listOf(newer), result = BackupResult(UiText.Res(R.string.settings_backup_recovery_save_failed), failed = true))),
    )

    /** The last copy is gone: the row with it, only the message stays until it is dismissed. */
    @Test fun deleted() = snap(
        "settings-backup-recovery-deleted", heightDp = 1400,
        content = page(RecoveryUiState(result = BackupResult(UiText.Res(R.string.settings_backup_recovery_deleted), failed = false))),
    )

    @Test fun deleteConfirm() = snap("settings-backup-recovery-delete-confirm", heightDp = 900) {
        RecoveryDeleteSheet(newer, onConfirm = {}, onDismiss = {})
    }
}
