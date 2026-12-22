package dev.locus.feature.chat.agents

import dev.locus.core.designsystem.shownChatTitle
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentQuotaState
import androidx.compose.material3.MaterialTheme
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.color
import dev.locus.core.data.acp.AgentSignIn
import androidx.compose.runtime.LaunchedEffect
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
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
    val signIn by viewModel.signIn.collectAsStateWithLifecycle()
    val signedOut by viewModel.signedOut.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val feedback = Locus.feedback
    val signedOutText = signedOut?.let { (name, ok) -> stringResource(if (ok) R.string.agents_signed_out else R.string.agents_sign_out_failed, name) }
    // Each time the screen shows (back from the terminal, a chat or the browser): installs and sign-ins may have changed.
    LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    LaunchedEffect(signedOutText) {
        if (signedOutText != null) {
            feedback.show(signedOutText, if (signedOut?.second == true) Tone.Neutral else Tone.Critical)
            viewModel.signedOutShown()
        }
    }
    OpenRefusedMessage(viewModel.refused, viewModel::refusedShown)
    AgentsScreen(
        state = state,
        install = install,
        signIn = signIn,
        projectId = projectId,
        sessions = sessions?.ui,
        actions = AgentsActions(
            onBack = onBack,
            onInstall = viewModel::install,
            onCancelInstall = viewModel::cancelInstall,
            onDismissInstall = viewModel::dismissInstall,
            onSignIn = onOpenTerminal,
            signIn = { agentId ->
                SignInActions(
                    onStart = { viewModel.startSignIn(agentId) },
                    onSubmit = viewModel::submitSignIn,
                    onAnswer = viewModel::answerSignIn,
                    onCancel = viewModel::cancelSignIn,
                    onDismiss = viewModel::dismissSignIn,
                    onTerminal = onOpenTerminal,
                )
            },
            onSignOut = viewModel::signOut,
            onStart = { agent, project, host -> viewModel.start(agent, project, host, onOpenChat) },
            onExplained = viewModel::explained,
            onOpenChat = onOpenChat,
            onSaveCustom = viewModel::saveCustom,
            onRemoveCustom = viewModel::removeCustom,
            onOpenLinux = onOpenLinux,
            onShowSessions = { viewModel.showSessions(it, projectId) },
            onMoreSessions = viewModel::moreSessions,
            onHideSessions = viewModel::hideSessions,
            onOpenSession = { viewModel.openSession(it, onOpenChat) },
            onRefreshQuota = viewModel::refreshQuota,
        ),
    )
}

/** The sheets the screen opens, one at a time. */
private sealed interface AgentsSheet {
    /** The agent the sheet is about; null only for a new custom agent. */
    val agentId: String?

    data class Details(override val agentId: String) : AgentsSheet
    data class Start(override val agentId: String) : AgentsSheet
    data class Explain(override val agentId: String) : AgentsSheet
    data class Custom(override val agentId: String?) : AgentsSheet
    data class Remove(override val agentId: String) : AgentsSheet

    /** Signing in; [start] is the chat to start once signed in ("project|host", empty parts for none). */
    data class SignIn(override val agentId: String, val start: String?) : AgentsSheet
    data class SignOut(override val agentId: String) : AgentsSheet

    /** The agent's earlier sessions in the screen's folder. */
    data class Sessions(override val agentId: String) : AgentsSheet
}

@Composable
internal fun AgentsScreen(
    state: AgentsUiState,
    install: AgentInstall?,
    projectId: String?,
    actions: AgentsActions,
    signIn: AgentSignIn? = null,
    /** The earlier-sessions sheet's state, once asked for. */
    sessions: SessionsUi? = null,
    /** Opens on this sheet, "details:<agent id>", "start:…", "explain:…", "signin:…" or "custom:" (screenshots). */
    initialSheet: String? = null,
    /** The time plan resets and readings are measured from (screenshots fix it). */
    now: Long = System.currentTimeMillis(),
) {
    var sheetKey by rememberSaveable { mutableStateOf(initialSheet) }
    val project = state.projects.firstOrNull { it.id == projectId }
    LocusListScreen(
        title = stringResource(R.string.agents_title),
        onBack = actions.onBack,
        subtitle = project?.name,
    ) {
        // Until the first state, not a card with only Add a custom agent that the agents then push down.
        if (!state.loaded) {
            item(key = "loading") { LoadingState(Modifier.fillParentMaxHeight(LOADING_HEIGHT)) }
            return@LocusListScreen
        }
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
        agentItems(state.agents, state.quotas, now, onOpen = { sheetKey = "details:$it" }, onAdd = { sheetKey = "custom:" })
        chatItems(state.chats, actions.onOpenChat)
    }
    sheetKey?.let(::sheetOf)?.let { sheet -> AgentsSheetHost(sheet, state, projectId, actions, signIn, sessions, now) { sheetKey = it } }
    if (install != null) {
        val spec = state.agents.firstOrNull { it.spec.id == install.agentId }?.spec
        // After an install, Sign in goes straight to the sign-in sheet.
        if (spec != null) InstallSheet(spec, install, actions, onSignInAgent = { sheetKey = "signin:${spec.id}" }, onStartChat = { sheetKey = "start:${spec.id}" })
    }
}

/** The agents, as one card, with Add custom agent at its end. */
private fun LazyListScope.agentItems(agents: List<AgentRow>, quotas: Map<String, AgentQuotaState>, now: Long, onOpen: (String) -> Unit, onAdd: () -> Unit) {
    item(key = "agents-label") { SectionLabel(stringResource(R.string.agents_section_agents)) }
    itemsIndexed(agents, key = { _, row -> "agent:${row.spec.id}" }) { i, row ->
        Box(Modifier.cardSegment(i, agents.size + 1)) {
            Column {
                if (i > 0) GroupDivider(inset = Insets.iconRow)
                AgentListRow(row, quotaView(row, quotas[row.spec.id]), now) { onOpen(row.spec.id) }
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
                    title = shownChatTitle(c.title),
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
private fun AgentsSheetHost(
    sheet: AgentsSheet,
    state: AgentsUiState,
    projectId: String?,
    actions: AgentsActions,
    signIn: AgentSignIn?,
    sessions: SessionsUi?,
    now: Long,
    go: (String?) -> Unit,
) {
    val close = { go(null) }
    val row = sheet.agentId?.let { id -> state.agents.firstOrNull { it.spec.id == id } }
    if (sheet is AgentsSheet.Custom) {
        CustomAgentSheet(existing = row?.spec, onDismiss = close) { name, command ->
            close()
            actions.onSaveCustom(name, command, sheet.agentId)
        }
        return
    }
    // The agent is gone (a custom one removed meanwhile): no sheet.
    if (row == null) return
    when (sheet) {
        is AgentsSheet.Details -> DetailsSheet(row, state, projectId, actions, now, go)
        is AgentsSheet.Explain -> ExplainSheet(row.spec, onDismiss = close) {
            actions.onExplained()
            go("start:${row.spec.id}")
        }
        is AgentsSheet.Start -> StartSheet(row, state, projectId, onDismiss = close) { project, host -> start(row, project, host, actions, go) }
        is AgentsSheet.SignIn -> AgentSignInSheet(row.spec, sheet.start, signIn?.takeIf { it.agentId == row.spec.id }, actions, close)
        is AgentsSheet.SignOut -> ConfirmAgentSheet(signOut = true, row, actions, close)
        is AgentsSheet.Remove -> ConfirmAgentSheet(signOut = false, row, actions, close)
        is AgentsSheet.Sessions -> AgentSessionsSheet(row, sessions, actions, close)
        is AgentsSheet.Custom -> Unit
    }
}

/** An agent's own sheet: what it is, its install and sign-in on the phone, and Start. */
@Composable
private fun DetailsSheet(row: AgentRow, state: AgentsUiState, projectId: String?, actions: AgentsActions, now: Long, go: (String?) -> Unit) {
    val close = { go(null) }
    AgentSheet(
        row = row,
        canStart = canStart(row, state, projectId),
        onDismiss = close,
        onStart = { go(if (state.explained) "start:${row.spec.id}" else "explain:${row.spec.id}") },
        onInstall = { close(); actions.onInstall(row.spec.id) },
        onSignIn = { go("signin:${row.spec.id}") },
        onTerminal = { command -> close(); actions.onSignIn(command) },
        onSignOut = { go("signout:${row.spec.id}") },
        onEdit = { go("custom:${row.spec.id}") },
        onRemove = { go("remove:${row.spec.id}") },
        onOpenLinux = { close(); actions.onOpenLinux() },
        // Only an agent that runs here can be asked; one that can't list sessions says so in the sheet.
        onSessions = { go("sessions:${row.spec.id}") }.takeIf { phoneReady(row) },
        plan = quotaView(row, state.quotas[row.spec.id]),
        now = now,
        onRefreshQuota = { actions.onRefreshQuota(row.spec.id) },
    )
}

/** Start from the Start sheet: on the phone an agent that isn't signed in signs in first, and the chat starts after. */
private fun start(row: AgentRow, project: String?, host: String?, actions: AgentsActions, go: (String?) -> Unit) {
    if (host == null && row.status == AgentPhoneStatus.NEEDS_SIGN_IN && row.spec.login != null) {
        go("signin:${row.spec.id}:${project.orEmpty()}|")
    } else {
        go(null)
        actions.onStart(row.spec.id, project, host)
    }
}

private fun sheetOf(key: String): AgentsSheet? {
    val id = key.substringAfter(':')
    return when (key.substringBefore(':')) {
        "signin" -> AgentsSheet.SignIn(id.substringBefore(':'), id.substringAfter(':', "").ifEmpty { null })
        "signout" -> AgentsSheet.SignOut(id)
        "details" -> AgentsSheet.Details(id)
        "start" -> AgentsSheet.Start(id)
        "explain" -> AgentsSheet.Explain(id)
        "custom" -> AgentsSheet.Custom(id.ifEmpty { null })
        "remove" -> AgentsSheet.Remove(id)
        "sessions" -> AgentsSheet.Sessions(id)
        else -> null
    }
}

/** Whether a chat can start: on the phone once it's installed, or on a linked machine. */
private fun canStart(row: AgentRow, state: AgentsUiState, projectId: String?): Boolean =
    phoneReady(row) || (if (projectId != null) projectId in state.machines else state.machines.isNotEmpty())

/** The agent is installed in Locus's Linux and can run there. */
internal fun phoneReady(row: AgentRow): Boolean = row.spec.runsOnPhone && row.status in setOf(
    AgentPhoneStatus.INSTALLED, AgentPhoneStatus.CHECKING_SIGN_IN, AgentPhoneStatus.NEEDS_SIGN_IN, AgentPhoneStatus.READY,
    AgentPhoneStatus.READY_NO_SIGN_IN, AgentPhoneStatus.RUNNING,
)

/** A withdrawn agent ([ExternalAgentSpec.phoneWithdrawn]) known not to be on the phone, so it can't run or be installed there. */
internal val AgentRow.withdrawnHere: Boolean get() = spec.phoneWithdrawn && status == AgentPhoneStatus.DESKTOP_ONLY

@Composable
private fun AgentListRow(row: AgentRow, plan: QuotaView?, now: Long, onClick: () -> Unit) {
    val (label, tone) = statusLabel(row.status)
    // The plan's tightest window, under where it runs: "Weekly 12% left · resets Mon".
    val quota = quotaLine(plan, now)
    ListRow(
        title = row.spec.name,
        subtitle = whereLine(row),
        subtitleMaxLines = 2,
        onClick = onClick,
        leading = { AgentLogo(row.spec) },
        meta = quota?.let { (text, quotaTone) ->
            {
                Text(
                    text,
                    style = LocusType.supporting,
                    color = if (quotaTone == Tone.Neutral) MaterialTheme.colorScheme.onSurfaceVariant else quotaTone.color(),
                    maxLines = 2,
                )
            }
        },
        trailing = { LocusChip(label, tone = tone, dot = row.status == AgentPhoneStatus.RUNNING) },
    )
}

/** The share of the screen the loading state takes, so its spinner sits in the middle. */
private const val LOADING_HEIGHT = 0.6f
