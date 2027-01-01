package dev.locus.feature.settings

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.backup.BackupPermissions
import dev.locus.core.backup.PermissionKind
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SwitchRow

/**
 * The restore preview's block about what a backup allows without asking (docs/design/backup.md, "Permissions in a
 * backup"): what there is, one switch that restores it too, and what this version can't restore. Not there at
 * all when the backup has nothing of the kind. What the switch leaves out is said under the card.
 */
@Composable
internal fun BackupPermissionsCard(permissions: BackupPermissions, on: Boolean, onChange: (Boolean) -> Unit) {
    if (permissions.isEmpty) return
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        PermissionPieces(permissions, on, onChange)
        // Under the card, at its full width: beside the switch these lines made a column of twenty.
        if (permissions.items.isNotEmpty()) SectionNote(stringResource(R.string.settings_backup_allows_note))
    }
}

@Composable
private fun PermissionPieces(permissions: BackupPermissions, on: Boolean, onChange: (Boolean) -> Unit) {
    val allowed = permissions.items.isNotEmpty()
    JoinedList {
        if (allowed) {
            piece {
                ListRow(
                    title = stringResource(R.string.settings_backup_allows_title),
                    titleMaxLines = 2,
                    subtitle = allowedText(LocalResources.current, permissions.items),
                    subtitleMaxLines = Int.MAX_VALUE,
                    leading = { IconTile(LocusIcons.Shield) },
                )
            }
            piece {
                SwitchRow(
                    title = stringResource(R.string.settings_backup_allows_switch),
                    checked = on,
                    onCheckedChange = onChange,
                    subtitle = stringResource(R.string.settings_backup_allows_switch_text),
                )
            }
        }
        if (permissions.settingsUnreadable || permissions.unknown) {
            piece {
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
}

/** One line for each kind, in [PermissionKind]'s order. */
internal fun allowedText(res: Resources, items: Map<PermissionKind, Int>): String =
    PermissionKind.entries.mapNotNull { kind -> items[kind]?.let { kindText(res, kind, it) } }.joinToString("\n")

private fun kindText(res: Resources, kind: PermissionKind, n: Int): String = when (kind) {
    PermissionKind.PROXY -> res.getString(R.string.settings_backup_allows_proxy)
    PermissionKind.REVIEWER -> res.getString(R.string.settings_backup_allows_reviewer)
    PermissionKind.AUTO -> res.getString(R.string.settings_backup_allows_auto)
    PermissionKind.AUTOMATION -> res.getString(R.string.settings_backup_allows_automation)
    PermissionKind.TELEGRAM -> res.getString(R.string.settings_backup_allows_telegram)
    else -> res.getQuantityString(COUNTED.getValue(kind), n, n)
}

/** The kinds whose line says how many there are. */
private val COUNTED = mapOf(
    PermissionKind.TOOLS to R.plurals.settings_backup_allows_tools,
    PermissionKind.APPROVALS to R.plurals.settings_backup_allows_approvals,
    PermissionKind.PROJECTS to R.plurals.settings_backup_allows_projects,
    PermissionKind.TASKS to R.plurals.settings_backup_allows_tasks,
    PermissionKind.RULES to R.plurals.settings_backup_allows_rules,
    PermissionKind.REMOTES to R.plurals.settings_backup_allows_remotes,
    PermissionKind.AGENTS to R.plurals.settings_backup_allows_agents,
    PermissionKind.LOCAL_CONNECTORS to R.plurals.settings_backup_allows_local_connectors,
    PermissionKind.AGENT_INSTRUCTIONS to R.plurals.settings_backup_allows_agent_instructions,
    PermissionKind.CONNECTOR_TOOLS to R.plurals.settings_backup_allows_connector_tools,
    PermissionKind.CONNECTOR_SKILLS to R.plurals.settings_backup_allows_connector_skills,
    PermissionKind.FOLDERS to R.plurals.settings_backup_allows_folders,
    PermissionKind.PROVIDER_PROXIES to R.plurals.settings_backup_allows_provider_proxies,
    PermissionKind.CERTIFICATES to R.plurals.settings_backup_allows_certificates,
    PermissionKind.PROVIDER_CERTIFICATES to R.plurals.settings_backup_allows_provider_certificates,
)
