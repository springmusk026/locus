package dev.locus.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.BackupUse
import dev.locus.core.model.SettingsDestination

/**
 * The project editor's "Backup models" row (docs/design/fallbacks.md, "Per project and chat"): the project's choice,
 * which opens the three choices in a sheet. It saves as it changes, like the snapshots switch. With no backup model
 * set up yet it still opens, says so and links to Settings → Models; a project with no provider of its own works the
 * same, since "same provider" means each chat's own.
 */
@Composable
internal fun ProjectBackupRow(use: BackupUse, noBackups: Boolean, onPick: (BackupUse) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val label = stringResource(use.labelRes)
    JoinedList {
        piece {
            ListRow(
                title = stringResource(R.string.chat_projecteditor_backups_row),
                subtitle = if (noBackups) listOf(label, stringResource(R.string.chat_backup_none_set)).joinToString("\n") else label,
                titleMaxLines = 2,
                subtitleMaxLines = 4,
                leading = { Icon(LocusIcons.Regenerate, null) },
                trailing = { Icon(LocusIcons.ChevronRight, null) },
                onClick = { open = true },
            )
        }
    }
    SheetWhen(open) {
        LocusSheet(title = stringResource(R.string.chat_projecteditor_backups), subtitle = stringResource(R.string.chat_projecteditor_backups_subtitle), onDismiss = { open = false }) {
            BackupUseRows(selected = use, onPick = { onPick(it); open = false })
            if (noBackups) SettingsLink(SettingsDestination.Models, Modifier.padding(top = Spacing.sm), hint = stringResource(R.string.chat_backup_none_set))
            SectionNote(stringResource(R.string.chat_backup_keys_note), Modifier.padding(top = Spacing.sm))
        }
    }
}

/** What the editor says under the row: when it applies, and that a chat can narrow it; with nothing set up, where to add backups. */
@Composable
internal fun ProjectBackupNote(noBackups: Boolean) {
    Column {
        SectionNote(stringResource(R.string.chat_projecteditor_backups_note), Modifier.padding(top = Spacing.sm))
        if (noBackups) SettingsLink(SettingsDestination.Models, Modifier.padding(top = Spacing.xs))
    }
}
