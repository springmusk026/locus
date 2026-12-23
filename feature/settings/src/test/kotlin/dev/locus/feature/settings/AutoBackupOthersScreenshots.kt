package dev.locus.feature.settings

import androidx.compose.runtime.Composable
import dev.locus.core.data.backup.BackupEstimate
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/**
 * Settings → Backup & restore → Automatic backups when the folder holds automatic backups this phone has no record
 * of (#861): the note with "Count them too", for one and for several, the action off while a backup runs, and the
 * sheet that asks first.
 */
class AutoBackupOthersScreenshots : ScreenshotTest() {
    private val on = AutoBackupUiState(
        enabled = true,
        folderName = "Backups",
        lastRunAt = 1_767_234_900_000,
        lastOutcome = AutoBackupOutcome.Success,
        otherBackups = 4,
    )

    private fun page(state: AutoBackupUiState) = @Composable {
        BackupSettings(
            BackupUiState(estimate = BackupEstimate(48_300_000, 1_240_000_000)),
            onBack = {}, onIncludeWorkspace = {}, onIncludeVault = {}, onBackUp = {}, onCancelBackup = {}, onDismissResult = {}, onRestore = {},
            autoBackup = state,
        )
    }

    @Test fun several() = snap("settings-backup-auto-others", heightDp = 2600, content = page(on))

    @Test fun one() = snap("settings-backup-auto-others-one", heightDp = 2600, content = page(on.copy(otherBackups = 1)))

    @Test fun running() = snap("settings-backup-auto-others-running", heightDp = 2600, content = page(on.copy(running = true)))

    /** Android stopped the last one for time (#906): what happened, and that the earlier copies are kept. */
    @Test fun outOfTime() = snap("settings-backup-auto-out-of-time", heightDp = 2600, content = page(on.copy(lastOutcome = AutoBackupOutcome.OutOfTime, otherBackups = 0)))

    @Test fun confirm() = snap("settings-backup-auto-others-confirm", heightDp = 900) {
        OtherBackupsSheet(on.copy(askingOthers = 4), onConfirm = {}, onDismiss = {})
    }

    @Test fun confirmKeepOne() = snap("settings-backup-auto-others-confirm-keep-one", heightDp = 900) {
        OtherBackupsSheet(on.copy(keep = 1, askingOthers = 1), onConfirm = {}, onDismiss = {})
    }
}
