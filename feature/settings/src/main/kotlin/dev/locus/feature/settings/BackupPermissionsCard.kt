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

private fun kindText(res: Resources, kind: PermissionKind, n: Int): String = when (kind) {
    PermissionKind.TOOLS -> res.getQuantityString(R.plurals.settings_backup_allows_tools, n, n)
    PermissionKind.APPROVALS -> res.getQuantityString(R.plurals.settings_backup_allows_approvals, n, n)
    PermissionKind.PROJECTS -> res.getQuantityString(R.plurals.settings_backup_allows_projects, n, n)
    PermissionKind.TASKS -> res.getQuantityString(R.plurals.settings_backup_allows_tasks, n, n)
    PermissionKind.RULES -> res.getQuantityString(R.plurals.settings_backup_allows_rules, n, n)
    PermissionKind.REMOTES -> res.getQuantityString(R.plurals.settings_backup_allows_remotes, n, n)
    PermissionKind.AGENTS -> res.getQuantityString(R.plurals.settings_backup_allows_agents, n, n)
    PermissionKind.LOCAL_CONNECTORS -> res.getQuantityString(R.plurals.settings_backup_allows_local_connectors, n, n)
    PermissionKind.AGENT_INSTRUCTIONS -> res.getQuantityString(R.plurals.settings_backup_allows_agent_instructions, n, n)
    PermissionKind.CONNECTOR_TOOLS -> res.getQuantityString(R.plurals.settings_backup_allows_connector_tools, n, n)
    PermissionKind.FOLDERS -> res.getQuantityString(R.plurals.settings_backup_allows_folders, n, n)
    PermissionKind.CERTIFICATES -> res.getQuantityString(R.plurals.settings_backup_allows_certificates, n, n)
    PermissionKind.PROXY -> res.getString(R.string.settings_backup_allows_proxy)
    PermissionKind.REVIEWER -> res.getString(R.string.settings_backup_allows_reviewer)
    PermissionKind.AUTOMATION -> res.getString(R.string.settings_backup_allows_automation)
    PermissionKind.TELEGRAM -> res.getString(R.string.settings_backup_allows_telegram)
}
