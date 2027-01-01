package dev.locus.feature.library

import dev.locus.core.designsystem.joinedItems
import dev.locus.core.designsystem.ButtonSpec
import androidx.compose.runtime.Immutable
import dev.locus.core.data.mcp.LocalMcpHealth
import dev.locus.core.data.mcp.McpListing
import dev.locus.core.data.mcp.McpSkillList
import dev.locus.core.data.mcp.PendingTool
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.data.repository.KeyState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.ui.descriptionText
import dev.locus.core.ui.displayName

// Library → Connectors: the tab's state and view-model actions, what waits and the rows (ConnectorsTab in
// LibraryScreen.kt puts them together; ConnectorDetails.kt and ConnectorSheets.kt have what they open).

/**
 * [ConnectorsTab]'s own state: which connector's key, removal, tool review or Home Assistant rules is
 * open. [ConnectorsTab] creates each value, so its saved-state key stays there; this reads and writes
 * them for the tab's parts.
 */
@androidx.compose.runtime.Stable
internal data class ConnectorsTabState(
    private val secretForState: androidx.compose.runtime.MutableState<Pair<ConnectorEntry, String>?>,
    private val removingState: androidx.compose.runtime.MutableState<ConnectorEntry?>,
    private val reviewingToolsState: androidx.compose.runtime.MutableState<String?>,
    private val editingRulesState: androidx.compose.runtime.MutableState<String?>,
    private val openState: androidx.compose.runtime.MutableState<String?>,
    private val reviewingSkillState: androidx.compose.runtime.MutableState<String?>,
) {
    var secretFor by secretForState
    var removing by removingState
    var reviewingTools by reviewingToolsState
    var editingRules by editingRulesState

    /** The connector whose details are open, by its [listKey]. */
    var open by openState

    /** The address of the skill of that connector under review. */
    var reviewingSkill by reviewingSkillState
}

/** What the page knows a connector by: a draft that updates one in use has the same id. */
internal val ConnectorEntry.listKey: String get() = (if (draft) "draft:" else "active:") + connector.id

/** What the Connectors tab asks of [LibraryViewModel]: its parts get these, not the view model. */
internal class ConnectorActions(
    val cancelSignIn: () -> Unit,
    val dismissSignIn: () -> Unit,
    val startLocalMcp: (String) -> Unit,
    val stopLocalMcp: (String) -> Unit,
    val approveConnector: (shown: Connector) -> Unit,
    val rejectConnector: (String) -> Unit,
    val signIn: (id: String, name: String) -> Unit,
    val confirmKey: (shown: Connector) -> Unit,
    val resetServiceSetup: () -> Unit,
    val testService: (dev.locus.core.data.connectors.ConnectorTemplate, String, String, String) -> Unit,
    val addService: (dev.locus.core.data.connectors.ConnectorTemplate, String, String, String) -> Unit,
    val testHomeAssistant: (String, String) -> Unit,
    val addHomeAssistant: (String, Boolean, String, Connector.HomeAssistantRules) -> Unit,
    val setHomeAssistantRules: (String, Connector.HomeAssistantRules) -> Unit,
    val addMcpTemplate: (dev.locus.core.data.mcp.McpTemplate, String, String?, List<Pair<String, String>>, Boolean) -> Unit,
    val addMcpServer: (name: String, url: String, token: String?, sentAs: Connector.Auth) -> Unit,
    val addLocalMcpServer: (name: String, command: String, args: List<String>, env: List<Pair<String, String>>) -> Unit,
    val setSecret: (shown: Connector, name: String, value: String) -> Unit,
    val approveTools: (id: String, shown: List<PendingTool>) -> List<PendingTool>?,
    val checkToolsAgain: (String, () -> Unit) -> Unit,
    val removeConnector: (String) -> Unit,
    /** The skills of the connectors' servers. */
    val skills: ServerSkillsModel,
    /** The page that installs Linux, which local servers run in. */
    val openLinux: () -> Unit,
)

internal fun LibraryViewModel.connectorActions(onOpenLinux: () -> Unit = {}) = ConnectorActions(
    cancelSignIn = ::cancelSignIn,
    dismissSignIn = ::dismissSignIn,
    startLocalMcp = ::startLocalMcp,
    stopLocalMcp = ::stopLocalMcp,
    approveConnector = ::approveConnector,
    rejectConnector = ::rejectConnector,
    signIn = ::signIn,
    confirmKey = ::confirmKey,
    resetServiceSetup = ::resetServiceSetup,
    testService = ::testService,
    addService = ::addService,
    testHomeAssistant = ::testHomeAssistant,
    addHomeAssistant = ::addHomeAssistant,
    setHomeAssistantRules = ::setHomeAssistantRules,
    addMcpTemplate = ::addMcpTemplate,
    addMcpServer = ::addMcpServer,
    addLocalMcpServer = ::addLocalMcpServer,
    setSecret = ::setSecret,
    approveTools = ::approveTools,
    checkToolsAgain = ::checkToolsAgain,
    removeConnector = ::removeConnector,
    skills = serverSkills,
    openLinux = onOpenLinux,
)

/** The remote MCP servers already in use (their sign-in or key in place), whose tools are checked for changes. */
internal fun remoteMcpInUse(connectors: List<ConnectorEntry>): List<String> =
    connectors.filter { it.connector.kind == "mcp" && it.connector.local == null && !it.draft && (it.hasSecret || it.connector.auth.type == "none") }
        .map { it.connector.id }

/** What the Connectors page draws: the connectors, and what their servers have said since. */
@Immutable
internal class ConnectorsView(
    val connectors: List<ConnectorEntry>,
    val toolChanges: Map<String, List<PendingTool>>,
    /** Servers whose last tool listing stopped before the end of the list ([dev.locus.core.data.mcp.McpToolPages]). */
    val partLists: Map<String, McpListing.Partial> = emptyMap(),
    val signIn: SignInStatus? = null,
    /** The skills of the servers asked for them in this run. */
    val skills: Map<String, McpSkillList> = emptyMap(),
) {
    fun needsUser(entry: ConnectorEntry) = entry.needsUser(toolChanges[entry.connector.id].orEmpty(), skills[entry.connector.id])
}

/** Whether a connector waits for the user: a draft, a server that didn't start, or tools or approved skills that aren't as they were approved. */
internal fun ConnectorEntry.needsUser(pending: List<PendingTool>, skills: McpSkillList? = null): Boolean =
    draft || health is LocalMcpHealth.Failed || pending.isNotEmpty() || (skills?.waiting ?: 0) > 0

/** Connectors: what waits first, then the ones in use, and Add a connector under the list. */
@Composable
internal fun ConnectorsPage(view: ConnectorsView, ui: ConnectorsTabState, onAddingMcp: (String?) -> Unit, actions: ConnectorActions, modifier: Modifier = Modifier) {
    val (needing, others) = view.connectors.partition(view::needsUser)
    val waiting = needing.map { connectorWaiting(it, view, ui, actions) }
    KindPage(modifier, add = ButtonSpec(stringResource(R.string.library_connectors_add), { onAddingMcp(McpStep.SERVICES) })) {
        view.signIn?.let { item(key = "sign-in") { SignInNote(it, actions) } }
        waiting(waiting)
        if (others.isNotEmpty()) {
            if (waiting.isNotEmpty()) item(key = "in-use") { SectionLabel(stringResource(R.string.library_connectors_in_use), large = true) }
            joinedItems(others, key = { it.listKey }) { ConnectorListRow(it, view.partLists[it.connector.id], onOpen = { ui.open = it.listKey }) }
        }
        if (view.connectors.isEmpty()) item(key = "none") { NothingYet(stringResource(R.string.library_connectors_empty_title), stringResource(R.string.library_connectors_intro)) }
        else item(key = "intro") { SectionNote(stringResource(R.string.library_connectors_intro), Modifier.padding(top = Spacing.lg)) }
    }
}

/** An MCP sign-in in progress (Cancel), which waits for the browser, or one that failed. */
@Composable
private fun SignInNote(status: SignInStatus, actions: ConnectorActions) {
    val modifier = Modifier.padding(bottom = Spacing.md)
    when (status) {
        is SignInStatus.Working -> ProgressRow(
            stringResource(R.string.library_connectors_signing_in_title), stringResource(R.string.library_connectors_signing_in_body, status.label), LocusIcons.Globe, actions.cancelSignIn, modifier,
        )
        is SignInStatus.Failed -> ProblemSurface(stringResource(R.string.library_connectors_sign_in_failed_title), status.message.asString(), actions.dismissSignIn, modifier, onRetry = status.retry)
    }
}

/** What a connector waits for, most pressing first. The button starts it, or opens the review: nothing is approved from here. */
@Composable
private fun connectorWaiting(entry: ConnectorEntry, view: ConnectorsView, ui: ConnectorsTabState, actions: ConnectorActions): Waiting {
    val c = entry.connector
    val pending = view.toolChanges[c.id].orEmpty()
    val title = c.displayName(LocalResources.current)
    val health = entry.health
    val key = entry.listKey
    val open = { ui.open = key }
    return when {
        entry.draft -> Waiting(
            key, title, stringResource(R.string.library_badge_needs_review), c.descriptionText(LocalResources.current).ifBlank { connectorSubtitle(c) }, LibraryKind.CONNECTORS.icon,
            stringResource(R.string.library_action_review), open,
        )
        health is LocalMcpHealth.Failed -> Waiting(
            key, title, stringResource(R.string.library_localmcp_failed_label), health.reason.replaceFirstChar { it.uppercase() }, LocusIcons.Alert,
            stringResource(R.string.library_action_try_again), open, Tone.Critical,
            // Without its key it can't start; the details have where to add it.
            onAction = { if (entry.hasSecret) actions.startLocalMcp(c.id) else open() },
        )
        pending.isEmpty() -> Waiting(
            key, title, stringResource(R.string.library_serverskills_waiting_badge), skillChangesSummary(view.skills[c.id]).orEmpty(), LibraryKind.SKILLS.icon,
            stringResource(R.string.library_action_review), open,
        )
        else -> Waiting(
            key, title, toolChangesBadge(pending).orEmpty(), toolChangesSummary(pending), LocusIcons.Tool,
            stringResource(toolReviewAction(pending)), open, onAction = { ui.reviewingTools = c.id },
        )
    }
}

/** A connector in use: where it is, and what it still needs from the user, if anything. */
@Composable
private fun ConnectorListRow(entry: ConnectorEntry, partList: McpListing.Partial?, onOpen: () -> Unit) {
    val c = entry.connector
    LibraryRow(
        title = c.displayName(LocalResources.current),
        subtitle = connectorSubtitle(c),
        onClick = onOpen,
        leading = { ConnectorTile(c) },
        note = connectorNeeds(entry),
        fact = if (partList != null) stringResource(R.string.library_toollist_title) else localState(entry),
    )
}

/** What a local server is doing. */
@Composable
private fun localState(entry: ConnectorEntry): String? = when (entry.health) {
    is LocalMcpHealth.Running -> stringResource(R.string.library_localmcp_badge_running)
    LocalMcpHealth.Starting -> stringResource(R.string.library_localmcp_badge_starting)
    else -> null
}

/** Where a connector runs or talks to, and how many operations one that isn't an MCP server has. */
@Composable
internal fun connectorSubtitle(c: Connector): String = when {
    c.local != null -> stringResource(R.string.library_localmcp_subtitle)
    c.kind == "mcp" -> stringResource(R.string.library_connectors_subtitle_mcp, c.host)
    else -> pluralStringResource(R.plurals.library_connectors_subtitle_operations, c.operations.size, c.host, c.operations.size)
}

/** The key or sign-in a connector lacks; null when it has what it needs. */
@Composable
private fun connectorNeeds(entry: ConnectorEntry): String? = when {
    entry.key == KeyState.Unconfirmed -> stringResource(R.string.library_connectors_badge_confirm_key)
    entry.hasSecret -> null
    entry.connector.auth.type == "oauth" -> stringResource(R.string.library_connectors_badge_sign_in)
    else -> stringResource(R.string.library_connectors_badge_needs_key)
}
