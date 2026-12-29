package dev.locus.feature.settings

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.backup.BackupPermissions
import dev.locus.core.data.backup.PermissionKind
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SwitchRow

/**
 * The restore preview's block about what a backup allows without asking (docs/design/backup.md, "Permissions in a
 * backup"): what there is, one switch that restores it too, and what this version can't restore. Not there at
 * all when the backup has nothing of the kind.
 */
@Composable
internal fun BackupPermissionsCard(permissions: BackupPermissions, on: Boolean, onChange: (Boolean) -> Unit) {
    if (permissions.isEmpty) return
    val allowed = permissions.items.isNotEmpty()
    CardGroup {
        if (allowed) {
            ListRow(
                title = stringResource(R.string.settings_backup_allows_title),
                titleMaxLines = 2,
                subtitle = allowedText(LocalResources.current, permissions.items),
                subtitleMaxLines = Int.MAX_VALUE,
                leading = { IconTile(LocusIcons.Shield) },
            )
            GroupDivider()
            SwitchRow(
                title = stringResource(R.string.settings_backup_allows_switch),
                checked = on,
                onCheckedChange = onChange,
                subtitle = stringResource(R.string.settings_backup_allows_switch_text),
            )
        }
        if (permissions.settingsUnreadable || permissions.unknown) {
            if (allowed) GroupDivider()
            ListRow(
                title = stringResource(if (permissions.settingsUnreadable) R.string.settings_backup_unreadable_title else R.string.settings_backup_unknown_title),
                titleMaxLines = 2,
                subtitle = stringResource(if (permissions.settingsUnreadable) R.string.settings_backup_unreadable_text else R.string.settings_backup_unknown_text),
                subtitleMaxLines = Int.MAX_VALUE,
                leading = { IconTile(LocusIcons.Info) },
            )
        }
    }
}

/** One line for each kind, in [PermissionKind]'s order. */
internal fun allowedText(res: Resources, items: Map<PermissionKind, Int>): String =
    PermissionKind.entries.mapNotNull { kind -> items[kind]?.let { kindText(res, kind, it) } }.joinToString("\n")

private fun kindText(res: Resources, kind: PermissionKind, n: Int): String {
    val counted = when (kind) {
        PermissionKind.TOOLS -> R.plurals.settings_backup_allows_tools
        PermissionKind.APPROVALS -> R.plurals.settings_backup_allows_approvals
        PermissionKind.PROJECTS -> R.plurals.settings_backup_allows_projects
        PermissionKind.TASKS -> R.plurals.settings_backup_allows_tasks
        PermissionKind.RULES -> R.plurals.settings_backup_allows_rules
        PermissionKind.REMOTES -> R.plurals.settings_backup_allows_remotes
        PermissionKind.AGENTS -> R.plurals.settings_backup_allows_agents
        PermissionKind.AGENT_INSTRUCTIONS -> R.plurals.settings_backup_allows_agent_instructions
        PermissionKind.CONNECTOR_TOOLS -> R.plurals.settings_backup_allows_connector_tools
        PermissionKind.FOLDERS -> R.plurals.settings_backup_allows_folders
        PermissionKind.REVIEWER -> return res.getString(R.string.settings_backup_allows_reviewer)
        PermissionKind.AUTOMATION -> return res.getString(R.string.settings_backup_allows_automation)
        PermissionKind.TELEGRAM -> return res.getString(R.string.settings_backup_allows_telegram)
    }
    return res.getQuantityString(counted, n, n)
}
