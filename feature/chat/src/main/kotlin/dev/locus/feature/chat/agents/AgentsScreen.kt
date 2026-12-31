package dev.locus.feature.chat.agents

import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetPages
import dev.locus.core.designsystem.isLargeFont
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
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.MachineAgentState
import androidx.compose.material3.MaterialTheme
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.color
import dev.locus.core.data.acp.AgentSignIn
import androidx.compose.runtime.LaunchedEffect
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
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
    val machineInstall by viewModel.machineInstall.collectAsStateWithLifecycle()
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
        machineInstall = machineInstall,
        signIn = signIn,
        projectId = projectId,
        sessions = sessions?.ui,
        actions = AgentsActions(
            onBack = onBack,
            onInstall = viewModel::install,
            onCancelInstall = viewModel::cancelInstall,
            onDismissInstall = viewModel::dismissInstall,
            onSignIn = onOpenTerminal,
            signIn = { agentId -> signInOn(viewModel, agentId, null, projectId, onOpenTerminal) },
            onSignOut = viewModel::signOut,
            onStart = { agent, choice -> viewModel.start(agent, choice, onOpenChat) },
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
            machines = AgentsMachineActions(
                onCheck = { at, force -> viewModel.checkMachine(at, projectId, force) },
                onInstall = { viewModel.installOn(it, projectId) },
                onCancelInstall = viewModel::cancelMachineInstall,
                onDismissInstall = viewModel::dismissMachineInstall,
                signIn = { signInOn(viewModel, it.agentId, it.hostId, projectId, onOpenTerminal) },
            ),
        ),
    )
}

/** Signing [agentId] in on the phone, or on machine [hostId]. */
private fun signInOn(viewModel: AgentsViewModel, agentId: String, hostId: String?, projectId: String?, onTerminal: (String) -> Unit) = SignInActions(
    onStart = { viewModel.startSignIn(agentId, hostId, projectId) },
    onSubmit = viewModel::submitSignIn,
    onAnswer = viewModel::answerSignIn,
    onCancel = viewModel::cancelSignIn,
    onDismiss = viewModel::dismissSignIn,
    onTerminal = onTerminal,
)

@Composable
internal fun AgentsScreen(
    state: AgentsUiState,
    install: AgentInstall?,
    projectId: String?,
    actions: AgentsActions,
    signIn: AgentSignIn? = null,
    machineInstall: AgentInstall? = null,
    /** The earlier-sessions sheet's state, once asked for. */
    sessions: SessionsUi? = null,
    /** Opens on this sheet, "details:<agent id>", "start:…", "machine:<agent id>:<host id>", "explain:…", "signin:…" or "custom:" (screenshots). */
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
        largeTitle = true,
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
        agentItems(state, state.whereIn(projectId), now, onOpen = { sheetKey = "details:$it" }, onAdd = { sheetKey = "custom:" })
        chatItems(state.chats, actions.onOpenChat)
    }
    SheetPages(sheetKey?.let(::sheetOf)?.let { OpenAgentsSheet.of(it, state, projectId, signIn, sessions) }, page = OpenAgentsSheet::page) { open ->
        AgentsSheetHost(open.sheet, open.row, open.state, projectId, actions, open.signIn, open.sessions, now) { sheetKey = it }
    }
    SheetFor(machineInstall) { MachineInstall(it, state, state.whereIn(projectId), actions) { key -> sheetKey = key } }
    SheetFor(install?.let { i -> state.agents.firstOrNull { it.spec.id == i.agentId }?.let { i to it.spec } }) { (running, spec) ->
        // After an install, Sign in goes straight to the sign-in sheet.
        InstallSheet(spec, running, actions, onSignInAgent = { sheetKey = "signin:${spec.id}" }, onStartChat = { sheetKey = "start:${spec.id}" })
    }
}

/** The agents, as one card, with Add custom agent at its end. */
private fun LazyListScope.agentItems(state: AgentsUiState, where: AgentWhere, now: Long, onOpen: (String) -> Unit, onAdd: () -> Unit) {
    val agents = state.agents
    item(key = "agents-label") { SectionLabel(stringResource(R.string.agents_section_agents)) }
    itemsIndexed(agents, key = { _, row -> "agent:${row.spec.id}" }) { i, row ->
        Box(Modifier.cardSegment(i, agents.size + 1)) {
            Column {
                if (i > 0) GroupDivider(inset = Insets.iconRow)
                AgentListRow(row, where, quotaView(row, state.quotas[row.spec.id]), now) { onOpen(row.spec.id) }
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

/** A locked chat's padlock, as home shows it. */
private val lockedMark: @Composable () -> Unit = {
    IconTile(LocusIcons.Lock, size = IconSize.tile, contentDescription = stringResource(R.string.chat_lock_locked_description))
}

/** The recent chats with external agents, when there are any. */
private fun LazyListScope.chatItems(chats: List<AgentChatRow>, onOpenChat: (String) -> Unit) {
    if (chats.isEmpty()) return
    item(key = "chats-label") { SectionLabel(stringResource(R.string.agents_section_chats)) }
    itemsIndexed(chats, key = { _, c -> "chat:${c.id}" }) { i, c ->
        Box(Modifier.cardSegment(i, chats.size)) {
            Column {
                if (i > 0) GroupDivider()
                val where = when (c.machine) {
                    null -> stringResource(R.string.agents_where_this_phone)
                    "" -> stringResource(R.string.agents_where_removed)
                    else -> stringResource(R.string.agents_where_on_machine, c.machine)
                }
                ListRow(
                    title = if (c.redacted) stringResource(R.string.chat_lock_hidden_title) else shownChatTitle(c.title),
                    subtitle = listOfNotNull(c.agentName, c.projectName, where, relativeTime(c.updatedAt)).joinToString(" · "),
                    subtitleMaxLines = 2,
                    onClick = { onOpenChat(c.id) },
                    leading = if (c.redacted) lockedMark else null,
                    trailing = { RowChevron() },
                )
            }
        }
    }
}

/**
 * An open [sheet] with what it shows, which it keeps while it slides away or makes way for the next: its agent's [row]
 * after the agent was removed, the [signIn] that is cleared once it worked.
 */
private data class OpenAgentsSheet(val sheet: AgentsSheet, val row: AgentRow?, val state: AgentsUiState, val signIn: AgentSignIn?, val sessions: SessionsUi?) {
    /** What's one page for [SheetPages]: a machine's own sheet and signing in there are two. */
    val page: String get() = sheet.javaClass.name + if ((sheet as? AgentsSheet.Machine)?.signIn == true) ":signin" else ""

    companion object {
        /** A sheet as it can be shown now; null when its agent or its machine was removed meanwhile. */
        fun of(sheet: AgentsSheet, state: AgentsUiState, projectId: String?, signIn: AgentSignIn?, sessions: SessionsUi?): OpenAgentsSheet? {
            val row = sheet.agentId?.let { id -> state.agents.firstOrNull { it.spec.id == id } }
            val shows = when (sheet) {
                is AgentsSheet.Custom -> true
                is AgentsSheet.Machine -> row != null && state.whereIn(projectId).machine(sheet.hostId) != null
                else -> row != null
            }
            return if (shows) OpenAgentsSheet(sheet, row, state, signIn, sessions) else null
        }
    }
}

/** The open sheet; [go] opens another by its key, or none with null. */
@Composable
private fun AgentsSheetHost(
    sheet: AgentsSheet,
    row: AgentRow?,
    state: AgentsUiState,
    projectId: String?,
    actions: AgentsActions,
    signIn: AgentSignIn?,
    sessions: SessionsUi?,
    now: Long,
    go: (String?) -> Unit,
) {
    val close = { go(null) }
    if (sheet is AgentsSheet.Custom) {
        CustomAgentSheet(existing = row?.spec, onDismiss = close) { name, command ->
            close()
            actions.onSaveCustom(name, command, sheet.agentId)
        }
        return
    }
    if (row == null) return
    when (sheet) {
        is AgentsSheet.Details -> DetailsSheet(row, state, projectId, actions, now, go)
        is AgentsSheet.Explain -> ExplainSheet(row.spec, onDismiss = close) {
            actions.onExplained()
            go(listOfNotNull("start:${row.spec.id}", sheet.hostId).joinToString(":"))
        }
        is AgentsSheet.Start -> StartPlace(row, state, projectId, sheet.hostId, actions, go)
        is AgentsSheet.Machine -> MachineSheets(row, sheet, state, projectId, signIn, actions, go)
        is AgentsSheet.SignIn -> AgentSignInSheet(row.spec, sheet.start, signIn?.takeIf { it.agentId == row.spec.id && it.hostId == null }, actions, close)
        is AgentsSheet.SignOut -> ConfirmAgentSheet(signOut = true, row, actions, close)
        is AgentsSheet.Remove -> ConfirmAgentSheet(signOut = false, row, actions, close)
        is AgentsSheet.Sessions -> AgentSessionsSheet(row, sessions, actions, close)
        is AgentsSheet.Custom -> Unit
    }
}

/** Where the chat runs, opening on [hostId], else on the agent's usual place in this project. */
@Composable
private fun StartPlace(row: AgentRow, state: AgentsUiState, projectId: String?, hostId: String?, actions: AgentsActions, go: (String?) -> Unit) {
    val where = state.whereIn(projectId)
    val usual = where.placeOf(row.spec.id)
    // On a machine asked for: the folder used there last, or its first.
    val last = if (hostId == null || usual?.hostId == hostId) usual else AgentPlace(hostId, where.recents[hostId]?.firstOrNull())
    PlaceSheet(
        row, placeOptions(where, state.projects, state.machines, projectId), where, projectId, last,
        action = stringResource(R.string.agents_start),
        onDismiss = { go(null) },
        onInstall = { go(null); actions.onInstall(row.spec.id) },
    ) { choice -> start(row, choice, actions, go) }
}

/** An agent's own sheet: what it is, its install and sign-in on the phone, its machines, and Start. */
@Composable
private fun DetailsSheet(row: AgentRow, state: AgentsUiState, projectId: String?, actions: AgentsActions, now: Long, go: (String?) -> Unit) {
    val close = { go(null) }
    AgentSheet(
        row = row,
        canStart = phoneReady(row) || state.whereIn(projectId).machines.isNotEmpty(),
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
        where = state.whereIn(projectId),
        onMachine = { host -> go("machine:${row.spec.id}:$host") },
    )
}

/** Start from the Start sheet: on the phone an agent that isn't signed in signs in first, and the chat starts after. */
private fun start(row: AgentRow, choice: PlaceChoice, actions: AgentsActions, go: (String?) -> Unit) {
    if (choice.hostId == null && row.status == AgentPhoneStatus.NEEDS_SIGN_IN && row.spec.login != null) {
        go("signin:${row.spec.id}:${choice.projectId.orEmpty()}|")
    } else {
        go(null)
        actions.onStart(row.spec.id, choice)
    }
}

/** The agent is installed in Locus's Linux and can run there. */
internal fun phoneReady(row: AgentRow): Boolean = row.spec.runsOnPhone && row.status in setOf(
    AgentPhoneStatus.INSTALLED, AgentPhoneStatus.CHECKING_SIGN_IN, AgentPhoneStatus.NEEDS_SIGN_IN, AgentPhoneStatus.READY,
    AgentPhoneStatus.READY_NO_SIGN_IN, AgentPhoneStatus.RUNNING,
)

/** A withdrawn agent ([ExternalAgentSpec.phoneWithdrawn]) known not to be on the phone, so it can't run or be installed there. */
internal val AgentRow.withdrawnHere: Boolean get() = spec.phoneWithdrawn && status == AgentPhoneStatus.DESKTOP_ONLY

@Composable
private fun AgentListRow(row: AgentRow, where: AgentWhere, plan: QuotaView?, now: Long, onClick: () -> Unit) {
    val (label, tone) = statusChip(row.status)
    val free = row.status == AgentPhoneStatus.READY_NO_SIGN_IN
    // The machines it was last seen ready on; nothing is asked for the list.
    val ready = where.machines.filter { where.states[MachineAgent(row.spec.id, it.hostId)]?.status in READY_THERE }.joinToString(", ") { it.alias }
    // The plan's tightest window, under where it runs: "Weekly 12% left · resets Mon".
    val quota = quotaLine(plan, now)
    val old = row.outgrown != null || where.outgrown(row.spec).isNotEmpty()
    val noted = free || old || quota != null
    val large = isLargeFont()
    val status = @Composable { LocusChip(label, tone = tone, dot = row.status == AgentPhoneStatus.RUNNING) }
    ListRow(
        title = row.spec.name,
        subtitle = if (ready.isEmpty()) whereLine(row) else stringResource(R.string.agents_machine_ready_on, ready),
        subtitleMaxLines = 2,
        onClick = onClick,
        leading = { AgentLogo(row.spec) },
        meta = if (!noted && !large) null else {
            {
                if (free) FreeModelsLine()
                OldVersionsOf(row, where)
                quota?.let { (text, quotaTone) ->
                    Text(
                        text,
                        style = LocusType.supporting,
                        color = if (quotaTone == Tone.Neutral) MaterialTheme.colorScheme.onSurfaceVariant else quotaTone.color(),
                        maxLines = 2,
                    )
                }
                if (large) status()
            }
        },
        // Beside a large title it was cut to "Need…".
        trailing = if (large) null else ({ status() }),
    )
}

private val READY_THERE = setOf(MachineAgentState.Status.READY, MachineAgentState.Status.READY_NO_SIGN_IN)

/** The share of the screen the loading state takes, so its spinner sits in the middle. */
private const val LOADING_HEIGHT = 0.6f
