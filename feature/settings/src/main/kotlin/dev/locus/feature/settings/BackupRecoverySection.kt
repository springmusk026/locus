package dev.locus.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.backup.RecoveryCopy
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.formatDateTime
import java.time.Instant
import java.time.ZoneId

/** The name the save dialog suggests for [copy]: `locus-recovered-2026-01-01.locusbackup`, the day it was kept. */
internal fun recoveredFileName(copy: RecoveryCopy, zone: ZoneId = ZoneId.systemDefault()): String =
    "locus-recovered-${Instant.ofEpochMilli(copy.keptAt).atZone(zone).toLocalDate()}.locusbackup"

/**
 * The route's side of the kept copies: the system's save dialog for one (by file name, saved, so it outlives Locus
 * being closed while the dialog is open; the answer then comes before the list is read again, so it goes to the view
 * model by name rather than being looked up in the list here), and the sheet that asks before a delete.
 */
@Composable
internal fun rememberRecoveryActions(viewModel: BackupViewModel, state: RecoveryUiState): RecoveryActions {
    var savingCopy by rememberSaveable { mutableStateOf<String?>(null) }
    val saveCopy = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val name = savingCopy
        savingCopy = null
        viewModel.saveRecoveryCopy(name, uri)
    }
    SheetFor(state.confirmDelete) { copy ->
        RecoveryDeleteSheet(copy, onConfirm = viewModel::confirmDeleteRecoveryCopy, onDismiss = viewModel::cancelDeleteRecoveryCopy)
    }
    return remember(viewModel, saveCopy) {
        RecoveryActions(
            onSave = { copy -> savingCopy = copy.name; saveCopy.launch(recoveredFileName(copy)) },
            onDelete = viewModel::askDeleteRecoveryCopy,
            onDismissResult = viewModel::dismissRecoveryResult,
        )
    }
}

/**
 * Earlier backups Locus kept because they couldn't be put back after a failed manual backup (docs/design/backup.md):
 * each with Save to… and Delete. Shown only while one is kept, or to say how the last save or delete went.
 */
internal fun LazyListScope.recoverySection(state: RecoveryUiState, actions: RecoveryActions) {
    if (state.copies.isEmpty() && state.result == null) return
    item { SectionLabel(stringResource(R.string.settings_backup_recovery_section), SectionPadding) }
    if (state.copies.isNotEmpty()) {
        item {
            CardGroup {
                state.copies.forEachIndexed { i, copy ->
                    if (i > 0) GroupDivider(inset = Insets.iconRow)
                    RecoveryCopyRow(copy, state, actions)
                }
            }
        }
        item { SectionNote(stringResource(R.string.settings_backup_recovery_note), NotePadding) }
    }
    state.result?.let { result ->
        item {
            Banner(
                text = result.text.asString(),
                tone = if (result.failed) Tone.Critical else Tone.Live,
                // Said when it appears: the outcome of a save or delete the user started and may have moved away from.
                modifier = NotePadding.semantics { liveRegion = LiveRegionMode.Polite },
                onDismiss = actions.onDismissResult,
            )
        }
    }
}

@Composable
private fun RecoveryCopyRow(copy: RecoveryCopy, state: RecoveryUiState, actions: RecoveryActions) {
    val work = state.working?.takeIf { it.name == copy.name }
    val kept = formatDateTime(copy.keptAt, DateSkeleton.FULL_DATE_TIME)
    // Each row has its own pair of buttons: TalkBack names the copy, as "Delete" alone doesn't say which.
    val deleteDescription = stringResource(R.string.settings_backup_recovery_delete_description, kept)
    val saveDescription = stringResource(R.string.settings_backup_recovery_save_description, kept)
    Column {
        ListRow(
            title = stringResource(R.string.settings_backup_recovery_title, kept),
            subtitle = when {
                work == null -> formatBytes(copy.bytes)
                work.deleting -> stringResource(R.string.settings_backup_recovery_deleting)
                else -> stringResource(R.string.settings_backup_recovery_saving)
            },
            titleMaxLines = 2,
            enabled = !state.busy,
            leading = { IconTile(LocusIcons.File) },
        )
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs, Alignment.End),
        ) {
            TextButton(
                onClick = { actions.onDelete(copy) },
                enabled = !state.busy,
                colors = ButtonDefaults.textButtonColors(contentColor = Locus.colors.critical),
                modifier = Modifier.semantics { contentDescription = deleteDescription },
            ) { Text(stringResource(R.string.settings_backup_recovery_delete)) }
            TextButton(
                onClick = { actions.onSave(copy) },
                enabled = !state.busy,
                modifier = Modifier.semantics { contentDescription = saveDescription },
            ) {
                Text(stringResource(R.string.settings_backup_recovery_save))
            }
        }
    }
}

/** Delete was pressed for [copy]: it's gone for good, so this asks first, in red. */
@Composable
internal fun RecoveryDeleteSheet(copy: RecoveryCopy, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConfirmSheet(
        title = stringResource(R.string.settings_backup_recovery_delete_title),
        message = stringResource(R.string.settings_backup_recovery_delete_message, formatDateTime(copy.keptAt, DateSkeleton.FULL_DATE_TIME)),
        confirmLabel = stringResource(R.string.settings_backup_recovery_delete),
        tone = Tone.Critical,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}
