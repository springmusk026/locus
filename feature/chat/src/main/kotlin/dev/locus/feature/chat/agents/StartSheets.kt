package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalAgentSpec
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
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.Project
import dev.locus.feature.chat.R

/** Shown once, before the first external chat: the agent's own tools run outside Locus's checks. */
@Composable
internal fun ExplainSheet(spec: ExternalAgentSpec, onDismiss: () -> Unit, onContinue: () -> Unit) {
    LocusSheet(
        title = stringResource(R.string.agents_explain_title),
        onDismiss = onDismiss,
        action = stringResource(R.string.agents_explain_continue),
        onAction = onContinue,
    ) {
        ExplainRow(LocusIcons.Shield, stringResource(R.string.agents_explain_tools, spec.name))
        ExplainRow(LocusIcons.Check, stringResource(R.string.agents_explain_shown))
        ExplainRow(LocusIcons.Key, stringResource(R.string.agents_explain_keys, spec.name))
        ExplainRow(LocusIcons.Stop, stringResource(R.string.agents_explain_stop))
    }
}

@Composable
private fun ExplainRow(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
        IconTile(icon)
        Text(text, Modifier.weight(1f).padding(top = Spacing.xs), style = LocusType.rowSupporting)
    }
}

/** Where the chat runs: a project's folder (or the whole workspace) on the phone, or the project's linked machine. */
@Composable
internal fun StartSheet(row: AgentRow, state: AgentsUiState, projectId: String?, onDismiss: () -> Unit, onStart: (String?, String?) -> Unit) {
    var project by rememberSaveable { mutableStateOf(projectId) }
    val machine = project?.let { state.machines[it] }
    val phone = phoneReady(row)
    // The phone when the agent runs there, else the project's machine.
    var onMachine by rememberSaveable(project) { mutableStateOf(!phone && machine != null) }
    LocusSheet(
        title = stringResource(R.string.agents_start_title, row.spec.name),
        onDismiss = onDismiss,
        action = stringResource(R.string.agents_start),
        actionEnabled = if (onMachine) machine != null else phone,
        onAction = { onStart(project, if (onMachine) machine?.hostId else null) },
    ) {
        if (projectId == null) FolderChoices(state.projects, project) { project = it }
        WhereChoices(row, state.projects.firstOrNull { it.id == project }, machine, onMachine) { onMachine = it }
        if (onMachine && machine != null) SupportingText(stringResource(R.string.agents_start_computer_note, row.spec.name, machine.alias), style = LocusType.rowSupporting)
    }
}

/**
 * Where a chat with [row] runs when it could be either (docs/design/unified-agent-chats.md, "Picking an agent"): this
 * phone or the computer [project] is linked to. Starts on the phone when the agent is ready there, else the computer.
 */
@Composable
internal fun WhereSheet(row: AgentRow, project: Project?, machine: AgentMachine?, onDismiss: () -> Unit, onStart: (hostId: String?) -> Unit) {
    // Not installed on the phone yet: the computer (the phone's row says to install first).
    val phone = phoneReady(row)
    var onMachine by rememberSaveable { mutableStateOf(!phone && machine != null) }
    LocusSheet(
        title = stringResource(R.string.agents_start_title, row.spec.name),
        onDismiss = onDismiss,
        action = stringResource(R.string.agents_start),
        actionEnabled = if (onMachine) machine != null else phone,
        onAction = { onStart(if (onMachine) machine?.hostId else null) },
    ) {
        WhereChoices(row, project, machine, onMachine) { onMachine = it }
        if (onMachine && machine != null) SupportingText(stringResource(R.string.agents_start_computer_note, row.spec.name, machine.alias), style = LocusType.rowSupporting)
    }
}

/** The folder the agent works in: the whole workspace or one project's. */
@Composable
private fun FolderChoices(projects: List<Project>, selected: String?, onPick: (String?) -> Unit) {
    SectionLabel(stringResource(R.string.agents_start_folder))
    CardGroup {
        ChoiceRow(stringResource(R.string.agents_start_workspace), "/workspace", selected == null) { onPick(null) }
        projects.forEach { p ->
            GroupDivider()
            ChoiceRow(p.name, "/workspace/${p.folder}", selected == p.id) { onPick(p.id) }
        }
    }
}

/** This phone, or the machine [project] is linked to. */
@Composable
internal fun WhereChoices(row: AgentRow, project: Project?, machine: AgentMachine?, onMachine: Boolean, onPick: (Boolean) -> Unit) {
    val phone = phoneReady(row)
    val phoneSubtitle = when {
        phone -> project?.folder?.let { "/workspace/$it" } ?: "/workspace"
        row.withdrawnHere -> stringResource(R.string.agents_start_no_phone_build)
        row.spec.phoneWithdrawn -> stringResource(R.string.agents_status_checking)
        row.spec.runsOnPhone -> stringResource(R.string.agents_start_install_first)
        else -> stringResource(R.string.agents_start_no_phone_build)
    }
    SectionLabel(stringResource(R.string.agents_start_where))
    CardGroup {
        ChoiceRow(stringResource(R.string.agents_where_this_phone), phoneSubtitle, !onMachine, enabled = phone, icon = LocusIcons.Phone) { onPick(false) }
        GroupDivider(inset = Insets.iconRow)
        ChoiceRow(
            machine?.let { stringResource(R.string.agents_where_on_machine, it.alias) } ?: stringResource(R.string.agents_start_computer),
            machine?.folder ?: stringResource(if (project == null) R.string.agents_start_pick_project else R.string.agents_start_link_computer),
            onMachine,
            enabled = machine != null,
            icon = LocusIcons.Server,
        ) { onPick(true) }
    }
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
        subtitleMaxLines = 2,
        onClick = onClick,
        enabled = enabled,
        leading = icon?.let { { IconTile(it) } },
        trailing = {
            if (selected && enabled) Icon(LocusIcons.Check, contentDescription = stringResource(R.string.agents_selected), tint = MaterialTheme.colorScheme.primary)
        },
    )
}

/** Add or change a custom agent: a name and the command that starts it in ACP mode. */
@Composable
internal fun CustomAgentSheet(existing: ExternalAgentSpec?, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(existing?.name.orEmpty()) }
    var command by rememberSaveable { mutableStateOf(existing?.command.orEmpty()) }
    val valid = CustomAgent.cleanName(name) != null && CustomAgent.cleanCommand(command) != null
    LocusSheet(
        title = stringResource(if (existing == null) R.string.agents_custom_add_title else R.string.agents_custom_edit_title),
        subtitle = stringResource(R.string.agents_custom_subtitle),
        onDismiss = onDismiss,
        action = stringResource(R.string.agents_save),
        actionEnabled = valid,
        onAction = { onSave(name, command) },
    ) {
        OutlinedTextField(
            name, { name = it.take(CustomAgent.MAX_NAME) }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.agents_custom_name)) }, singleLine = true,
        )
        OutlinedTextField(
            command, { command = it.take(CustomAgent.MAX_COMMAND) }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.agents_custom_command_label)) },
            placeholder = { Text(stringResource(R.string.agents_custom_command_hint)) },
            textStyle = LocusType.code,
            singleLine = true,
        )
        SupportingText(stringResource(R.string.agents_custom_note), style = LocusType.rowSupporting)
    }
}
