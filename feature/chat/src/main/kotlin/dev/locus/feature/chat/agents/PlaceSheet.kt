package dev.locus.feature.chat.agents

import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.SettingsDestination
import dev.locus.feature.chat.R

private val CHOICE_SAVER = listSaver<PlaceChoice, String?>(
    save = { listOf(it.hostId, it.projectId, it.folder) },
    restore = { (host, project, folder) -> PlaceChoice(host, project, folder) },
)

/**
 * Where a chat with [row]'s agent runs (docs/design/external-agents.md, "The flow"): this phone or a machine, then the
 * folder there. It opens on [last], so the same place again is one tap. [action] starts it with [onStart]; on a phone
 * the agent isn't on yet it's Install instead ([onInstall]).
 */
@Composable
internal fun PlaceSheet(
    row: AgentRow,
    options: PlaceOptions,
    where: AgentWhere,
    projectId: String?,
    last: AgentPlace?,
    action: String,
    onDismiss: () -> Unit,
    onInstall: () -> Unit,
    title: String = stringResource(R.string.agents_start_title, row.spec.name),
    /** A place that can't be picked: where the chat is now ("Continue on…"). */
    isCurrent: (PlaceChoice) -> Boolean = { false },
    onStart: (PlaceChoice) -> Unit,
) {
    val onPhone = phoneReady(row)
    val installable = row.status == AgentPhoneStatus.NOT_INSTALLED && row.spec.runsOnPhone && !row.spec.phoneWithdrawn && !row.spec.custom
    var choice by rememberSaveable(stateSaver = CHOICE_SAVER) { mutableStateOf(firstChoice(options, last, projectId, onPhone || installable)) }
    var browsing by rememberSaveable { mutableStateOf(false) }
    val machine = where.machine(choice.hostId)
    val folders = remember(options, choice) {
        foldersWith(choice, options.folders(choice.hostId), onMachine = machine != null)
    }
    val install = machine == null && installable
    LocusSheet(
        title = title,
        onDismiss = onDismiss,
        action = if (install) stringResource(R.string.agents_install) else action,
        actionEnabled = !isCurrent(choice) && if (machine == null) onPhone || installable else folders.any { it.choice == choice },
        onAction = { if (install) onInstall() else onStart(choice) },
    ) {
        RunsOn(row, options, where, choice, installable) { choice = it }
        FolderSection(folders, choice, machine, onPick = { choice = it }, onBrowse = { browsing = true })
        if (isCurrent(choice)) Says(stringResource(R.string.continue_on_here)) else PlaceNote(row, machine, folders.firstOrNull { it.choice == choice })
    }
    SheetFor(machine?.takeIf { browsing }) { machine ->
        MachineFolderSheet(machine, start = choice.folder, onDismiss = { browsing = false }) { path ->
            browsing = false
            choice = PlaceChoice(machine.hostId, projectId, path)
        }
    }
}

/** The [listed] folders, and first the one found by browsing, once it's picked. */
private fun foldersWith(choice: PlaceChoice, listed: List<FolderOption>, onMachine: Boolean): List<FolderOption> {
    val browsed = choice.folder?.takeIf { onMachine && listed.none { f -> f.choice == choice } }
    return listOfNotNull(browsed?.let { machineFolder(choice.hostId.orEmpty(), choice.projectId, it) }) + listed
}

/** This phone, every machine, and Add a machine. */
@Composable
private fun RunsOn(row: AgentRow, options: PlaceOptions, where: AgentWhere, choice: PlaceChoice, installable: Boolean, onPick: (PlaceChoice) -> Unit) {
    val settings = Locus.settings
    SectionLabel(stringResource(R.string.agents_start_where))
    CardGroup {
        ChoiceRow(
            stringResource(R.string.agents_where_this_phone), phoneLine(row), choice.hostId == null,
            enabled = phoneReady(row) || installable, icon = LocusIcons.Phone,
        ) { if (choice.hostId != null) onPick(options.phone.firstOrNull { it.choice.projectId == choice.projectId }?.choice ?: options.phone.first().choice) }
        options.machines.forEach { m ->
            GroupDivider(inset = Insets.iconRow)
            val seen = where.states[MachineAgent(row.spec.id, m.hostId)]?.takeIf { it.status != null }
            ChoiceRow(
                m.alias,
                if (m.confirmed) seen?.let { machineLabel(it).first } ?: stringResource(R.string.agents_pick_over_ssh) else stringResource(R.string.agents_place_unconfirmed),
                choice.hostId == m.hostId, enabled = m.confirmed, icon = LocusIcons.Server,
            ) { if (choice.hostId != m.hostId) onPick(options.folders(m.hostId).firstOrNull()?.choice ?: PlaceChoice(m.hostId, choice.projectId, null)) }
        }
        GroupDivider(inset = Insets.iconRow)
        AddRow(stringResource(R.string.agents_place_add_machine), onClick = { settings?.open(SettingsDestination.Ssh) })
    }
}

/** How the agent stands on the phone, for the phone's row. */
@Composable
private fun phoneLine(row: AgentRow): String = when {
    row.withdrawnHere || !row.spec.runsOnPhone -> stringResource(R.string.agents_start_no_phone_build)
    else -> statusLabel(row.status).first
}

/** The folder there; on a machine with Browse folders last. Nothing to choose with a single folder on the phone. */
@Composable
private fun FolderSection(folders: List<FolderOption>, choice: PlaceChoice, machine: AgentMachine?, onPick: (PlaceChoice) -> Unit, onBrowse: () -> Unit) {
    SectionLabel(stringResource(R.string.agents_start_folder))
    CardGroup {
        folders.forEachIndexed { i, f ->
            if (i > 0) GroupDivider()
            val title = f.project ?: if (machine == null) stringResource(R.string.agents_start_workspace) else f.path.substringAfterLast('/')
            ChoiceRow(title, if (f.synced) stringResource(R.string.agents_place_synced, f.path) else f.path, choice == f.choice) { onPick(f.choice) }
        }
        if (machine != null) {
            if (folders.isNotEmpty()) GroupDivider()
            AddRow(stringResource(R.string.agents_place_browse), icon = LocusIcons.Folder, onClick = onBrowse)
        }
    }
}

/** On a machine: what working there means, or that a folder is still to be picked. */
@Composable
private fun PlaceNote(row: AgentRow, machine: AgentMachine?, folder: FolderOption?) {
    if (machine == null) return
    val name = row.spec.name
    val text = when {
        folder == null -> stringResource(R.string.agents_place_pick_folder, machine.alias, name)
        folder.synced -> stringResource(R.string.agents_start_computer_note, name, machine.alias)
        else -> stringResource(R.string.agents_place_note, name, machine.alias)
    }
    SupportingText(text, style = LocusType.rowSupporting)
}

@Composable
private fun ChoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) {
    ListRow(
        title = title,
        subtitle = subtitle,
        subtitleMaxLines = 4,
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.semantics { this.selected = selected && enabled },
        leading = icon?.let { { IconTile(it) } },
        trailing = {
            if (selected && enabled) Icon(LocusIcons.Check, contentDescription = stringResource(R.string.agents_selected), tint = MaterialTheme.colorScheme.primary)
        },
    )
}
