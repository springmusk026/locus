package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusListScreen
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.cardSegment
import dev.locus.core.designsystem.relativeTime
import dev.locus.feature.chat.R

/**
 * External agents (docs/design/external-agents.md): Claude, Codex, Gemini and others, their state in
 * Locus's Linux, and the chats with them. [projectId] starts chats in that project.
 */
@Composable
fun AgentsRoute(
    projectId: String?,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit,
    onOpenTerminal: (String) -> Unit,
    onOpenLinux: () -> Unit,
    viewModel: AgentsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val install by viewModel.install.collectAsStateWithLifecycle()
    AgentsScreen(
        state = state,
        install = install,
        projectId = projectId,
        actions = AgentsActions(
            onBack = onBack,
            onInstall = viewModel::install,
            onCancelInstall = viewModel::cancelInstall,
            onDismissInstall = viewModel::dismissInstall,
            onSignIn = onOpenTerminal,
            onStart = { agent, project, host -> viewModel.start(agent, project, host, onOpenChat) },
            onExplained = viewModel::explained,
            onOpenChat = onOpenChat,
            onSaveCustom = viewModel::saveCustom,
            onRemoveCustom = viewModel::removeCustom,
            onOpenLinux = onOpenLinux,
        ),
    )
}

/** The sheets the screen opens, one at a time. */
private sealed interface AgentsSheet {
    data class Details(val agentId: String) : AgentsSheet
    data class Start(val agentId: String) : AgentsSheet
    data class Explain(val agentId: String) : AgentsSheet
    data class Custom(val agentId: String?) : AgentsSheet
    data class Remove(val agentId: String) : AgentsSheet
}

@Composable
internal fun AgentsScreen(
    state: AgentsUiState,
    install: AgentInstall?,
    projectId: String?,
    actions: AgentsActions,
    /** Opens on this sheet, "details:<agent id>", "start:…", "explain:…" or "custom:" (screenshots). */
    initialSheet: String? = null,
) {
    var sheetKey by rememberSaveable { mutableStateOf(initialSheet) }
    val project = state.projects.firstOrNull { it.id == projectId }
    LocusListScreen(
        title = stringResource(R.string.agents_title),
        onBack = actions.onBack,
        subtitle = project?.name,
    ) {
        item(key = "intro") { SectionNote(stringResource(R.string.agents_intro), Modifier.padding(top = Spacing.xs)) }
        if (state.agents.any { it.status == AgentPhoneStatus.LINUX_MISSING }) {
            item(key = "linux") {
                Banner(
                    stringResource(R.string.agents_linux_missing_body),
                    Tone.Info,
                    Modifier.padding(bottom = Spacing.sm),
                    title = stringResource(R.string.agents_linux_missing_title),
                ) { TextButton(onClick = actions.onOpenLinux) { Text(stringResource(R.string.agents_set_up_linux)) } }
            }
        }
        agentItems(state.agents, onOpen = { sheetKey = "details:$it" }, onAdd = { sheetKey = "custom:" })
        chatItems(state.chats, actions.onOpenChat)
    }
    sheetKey?.let(::sheetOf)?.let { sheet -> AgentsSheetHost(sheet, state, projectId, actions) { sheetKey = it } }
    if (install != null) {
        val spec = state.agents.firstOrNull { it.spec.id == install.agentId }?.spec
        if (spec != null) InstallSheet(spec, install, actions)
    }
}

/** The agents, as one card, with Add custom agent at its end. */
private fun LazyListScope.agentItems(agents: List<AgentRow>, onOpen: (String) -> Unit, onAdd: () -> Unit) {
    item(key = "agents-label") { SectionLabel(stringResource(R.string.agents_section_agents)) }
    itemsIndexed(agents, key = { _, row -> "agent:${row.spec.id}" }) { i, row ->
        Box(Modifier.cardSegment(i, agents.size + 1)) {
            Column {
                if (i > 0) GroupDivider(inset = Insets.iconRow)
                AgentListRow(row) { onOpen(row.spec.id) }
            }
        }
    }
    item(key = "add") {
        Box(Modifier.cardSegment(agents.size, agents.size + 1)) {
            Column {
                GroupDivider(inset = Insets.iconRow)
                AddRow(stringResource(R.string.agents_add_custom), onClick = onAdd)
            }
        }
    }
}

/** The recent chats with external agents, when there are any. */
private fun LazyListScope.chatItems(chats: List<AgentChatRow>, onOpenChat: (String) -> Unit) {
    if (chats.isEmpty()) return
    item(key = "chats-label") { SectionLabel(stringResource(R.string.agents_section_chats)) }
    itemsIndexed(chats, key = { _, c -> "chat:${c.id}" }) { i, c ->
        Box(Modifier.cardSegment(i, chats.size)) {
            Column {
                if (i > 0) GroupDivider()
                val where = c.machine?.let { stringResource(R.string.agents_where_on_machine, it) } ?: stringResource(R.string.agents_where_this_phone)
                ListRow(
                    title = c.title,
                    subtitle = listOfNotNull(c.agentName, c.projectName, where, relativeTime(c.updatedAt)).joinToString(" · "),
                    subtitleMaxLines = 2,
                    onClick = { onOpenChat(c.id) },
                    trailing = { RowChevron() },
                )
            }
        }
    }
}

/** The open sheet; [go] opens another by its key, or none with null. */
@Composable
private fun AgentsSheetHost(sheet: AgentsSheet, state: AgentsUiState, projectId: String?, actions: AgentsActions, go: (String?) -> Unit) {
    val close = { go(null) }
    val agentOf = { id: String -> state.agents.firstOrNull { it.spec.id == id } }
    when (sheet) {
        is AgentsSheet.Details -> agentOf(sheet.agentId)?.let { row ->
            AgentSheet(
                row = row,
                canStart = canStart(row, state, projectId),
                onDismiss = close,
                onStart = { go(if (state.explained) "start:${row.spec.id}" else "explain:${row.spec.id}") },
                onInstall = { close(); actions.onInstall(row.spec.id) },
                onSignIn = { command -> close(); actions.onSignIn(command) },
                onEdit = { go("custom:${row.spec.id}") },
                onRemove = { go("remove:${row.spec.id}") },
                onOpenLinux = { close(); actions.onOpenLinux() },
            )
        }
        is AgentsSheet.Explain -> agentOf(sheet.agentId)?.let { row ->
            ExplainSheet(row.spec, onDismiss = close) {
                actions.onExplained()
                go("start:${row.spec.id}")
            }
        }
        is AgentsSheet.Start -> agentOf(sheet.agentId)?.let { row ->
            StartSheet(row, state, projectId, onDismiss = close) { project, host ->
                close()
                actions.onStart(row.spec.id, project, host)
            }
        }
        is AgentsSheet.Custom -> CustomAgentSheet(existing = sheet.agentId?.let(agentOf)?.spec, onDismiss = close) { name, command ->
            close()
            actions.onSaveCustom(name, command, sheet.agentId)
        }
        is AgentsSheet.Remove -> agentOf(sheet.agentId)?.let { row ->
            ConfirmSheet(
                title = stringResource(R.string.agents_remove_title, row.spec.name),
                message = stringResource(R.string.agents_remove_body),
                confirmLabel = stringResource(R.string.agents_remove),
                onConfirm = { close(); actions.onRemoveCustom(row.spec.id) },
                onDismiss = close,
                tone = Tone.Critical,
            )
        }
    }
}

private fun sheetOf(key: String): AgentsSheet? {
    val id = key.substringAfter(':')
    return when (key.substringBefore(':')) {
        "details" -> AgentsSheet.Details(id)
        "start" -> AgentsSheet.Start(id)
        "explain" -> AgentsSheet.Explain(id)
        "custom" -> AgentsSheet.Custom(id.ifEmpty { null })
        "remove" -> AgentsSheet.Remove(id)
        else -> null
    }
}

/** Whether a chat can start: on the phone once it's installed, or on a linked machine. */
private fun canStart(row: AgentRow, state: AgentsUiState, projectId: String?): Boolean =
    phoneReady(row) || (if (projectId != null) projectId in state.machines else state.machines.isNotEmpty())

/** The agent is installed in Locus's Linux and can run there. */
internal fun phoneReady(row: AgentRow): Boolean = row.spec.runsOnPhone && row.status in setOf(
    AgentPhoneStatus.INSTALLED, AgentPhoneStatus.NEEDS_SIGN_IN, AgentPhoneStatus.READY, AgentPhoneStatus.RUNNING,
)

@Composable
private fun AgentListRow(row: AgentRow, onClick: () -> Unit) {
    val (label, tone) = statusLabel(row.status)
    ListRow(
        title = row.spec.name,
        subtitle = whereLine(row.spec),
        subtitleMaxLines = 2,
        onClick = onClick,
        leading = { AgentLogo(row.spec) },
        trailing = { LocusChip(label, tone = tone, dot = row.status == AgentPhoneStatus.RUNNING) },
    )
}
