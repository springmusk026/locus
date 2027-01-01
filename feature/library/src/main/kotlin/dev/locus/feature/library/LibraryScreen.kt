package dev.locus.feature.library

import dev.locus.core.data.mcp.McpSkillList
import dev.locus.core.data.mcp.PendingTool
import dev.locus.core.designsystem.SettingsActionFor
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.ui.McpSignInSheet
import dev.locus.core.designsystem.rememberTypedSecret
import dev.locus.core.model.SettingsDestination
import androidx.compose.runtime.mutableIntStateOf
import dev.locus.core.designsystem.asString
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.mcp.McpTemplates
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.data.repository.Library
import dev.locus.core.designsystem.rememberLocalNetworkGate
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.ConnectorIcon
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.repository.ProjectMemory
import androidx.compose.foundation.layout.Box

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryRoute(
    onBack: () -> Unit,
    initialTab: Int = 0,
    /** A template id from the catalogue to open right away (Settings → Integrations → Use the official MCP server). */
    initialTemplate: String? = null,
    /** Opens a chat (a workflow run from Library starts one). */
    onOpenChat: (String) -> Unit = {},
    /** Opens Memory's "Suggest memories from imported chats" right away (from an import's outcome). */
    suggestMemories: Boolean = false,
    /**
     * Opens Memory at what a chat's "Noted" row saved (docs/design/learning.md): [dev.locus.core.model.MemoryLink.PROFILE]
     * for About you (the top of the tab), or a note's key, whose editor opens.
     */
    openMemory: String? = null,
    /** Opens the page that installs Linux (a local MCP server runs in it). */
    onOpenLinux: () -> Unit = {},
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Once per visit, not again after a rotation.
    var openedMemory by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(viewModel, openMemory) {
        if (openMemory != null && !openedMemory) {
            viewModel.openMemory(openMemory)
            openedMemory = true
        }
    }
    var tab by rememberSaveable { mutableIntStateOf(if (initialTemplate != null) 2 else initialTab) }
    // Where Add an MCP server is: null (closed), the picker, the custom form, or a template's id.
    var addingMcp by rememberSaveable {
        mutableStateOf(
            when {
                initialTemplate == dev.locus.core.data.connectors.ConnectorTemplates.PICKER -> McpStep.SERVICES
                initialTemplate != null && McpTemplates.byId(initialTemplate) != null -> McpStep.template(initialTemplate)
                else -> null
            },
        )
    }

    val kind = LibraryKind.of(tab)
    val library = (state as? LibraryUiState.Ready)?.library
    val toolChanges by viewModel.pendingTools.collectAsStateWithLifecycle()
    val serverSkills by viewModel.serverSkills.lists.collectAsStateWithLifecycle()
    LocusScreen(stringResource(R.string.library_title), onBack = onBack, largeTitle = true) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            KindBar(kind, waitingCounts(library, toolChanges, serverSkills), onSelect = { tab = it.tab }, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm))
            when (val s = state) {
                LibraryUiState.Loading -> LoadingState()
                is LibraryUiState.Failed -> ErrorState(stringResource(R.string.library_load_failed_title), s.message.asString(), onRetry = viewModel::retryLoad)
                is LibraryUiState.Ready -> {
                    val error by viewModel.error.collectAsStateWithLifecycle()
                    error?.let { ActionProblem(it, onDismiss = viewModel::dismissError, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)) }
                    Box(Modifier.weight(1f)) {
                        when (kind) {
                            LibraryKind.MEMORY -> MemoryTab(s.library, viewModel, onOpenChat = onOpenChat, suggestNow = suggestMemories)
                            LibraryKind.SKILLS -> SkillsTab(s.library, viewModel, Modifier, onOpenChat = onOpenChat)
                            LibraryKind.PROMPTS -> PromptsTab()
                            LibraryKind.CONNECTORS -> ConnectorsTab(s.library, viewModel, Modifier, addingMcp, onAddingMcp = { addingMcp = it }, onOpenLinux = onOpenLinux)
                            LibraryKind.HELPERS -> AgentsTab(s.library, viewModel, Modifier)
                        }
                    }
                }
            }
        }
    }
}

/** How many things in each kind need the user: drafts to review, tools to approve, a server that didn't start. */
internal fun waitingCounts(library: Library?, toolChanges: Map<String, List<PendingTool>>, skills: Map<String, McpSkillList> = emptyMap()): Map<LibraryKind, Int> = if (library == null) emptyMap() else mapOf(
    LibraryKind.SKILLS to library.skills.count { it.draft },
    LibraryKind.CONNECTORS to library.connectors.count { it.needsUser(toolChanges[it.connector.id].orEmpty(), skills[it.connector.id]) },
    LibraryKind.HELPERS to library.agents.count { it.draft },
)

/** A Library action that failed: what and why, with Try again when it can be retried. */
@Composable
internal fun ActionProblem(error: LibraryError, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val message = error.message.asString()
    ProblemSurface(error.title.asString(), message, onDismiss, modifier, onRetry = error.retry) {
        // "… a GitHub token in Settings → Integrations → GitHub": a button that opens it, whatever language the message is in.
        SettingsActionFor(message, error.settings ?: SettingsDestination.inText(message))
    }
}

internal val listPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm, bottom = Spacing.xxl)

/** A memory topic and where it's saved: general memory ([project] null) or a project's own. */
internal data class MemoryTarget(val topic: AgentHome.MemoryTopic, val project: ProjectMemory? = null) {
    /** What a saved sheet remembers it by: the project's id (empty for general memory) and the topic's name. */
    val key: String get() = "${project?.projectId.orEmpty()}/${topic.name}"
}

/** What an open note's buttons do. Move shows on a project's notes only: general memory has nowhere to move to. */
internal class MemoryNoteActions(
    val onEdit: (MemoryTarget) -> Unit,
    val onForget: (MemoryTarget) -> Unit,
    val onMove: (MemoryTarget) -> Unit,
)

@Composable
private fun ConnectorsTab(
    library: Library,
    viewModel: LibraryViewModel,
    modifier: Modifier,
    addingMcp: String?,
    onAddingMcp: (String?) -> Unit,
    onOpenLinux: () -> Unit,
) {
    val ui = ConnectorsTabState(
        // The connector and the vault secret name being set: by id, so the sheet comes back after a rotation with
        // the key typed so far (kept in memory only), and a sheet closed by one never leaves a key behind (#554).
        secretForState = rememberSaveable { mutableStateOf<List<String>?>(null) }.let { ids ->
            remember(ids, library.connectors) { SecretForState(ids) { key -> library.connectors.firstOrNull { it.listKey == key } } }
        },
        removingState = remember { mutableStateOf<ConnectorEntry?>(null) },
        // The connector whose tool changes are being reviewed.
        reviewingToolsState = rememberSaveable { mutableStateOf<String?>(null) },
        // The connector whose details are open.
        openState = rememberSaveable { mutableStateOf<String?>(null) },
        // The Home Assistant server whose always-confirm rules are being edited.
        editingRulesState = rememberSaveable { mutableStateOf<String?>(null) },
        // The skill of the open connector being reviewed.
        reviewingSkillState = rememberSaveable { mutableStateOf<String?>(null) },
    )
    val setup by viewModel.serviceSetup.collectAsStateWithLifecycle()
    val signIn by viewModel.signInStatus.collectAsStateWithLifecycle()
    val toolChanges by viewModel.pendingTools.collectAsStateWithLifecycle()
    val partLists by viewModel.partToolLists.collectAsStateWithLifecycle()
    val actions = viewModel.connectorActions(onOpenLinux)
    // Look for tool changes on the remote servers already in use (their sign-in or key in place). Local
    // servers aren't started just for this; theirs show once a chat lists them.
    androidx.compose.runtime.LaunchedEffect(library.connectors) {
        viewModel.checkMcpTools(remoteMcpInUse(library.connectors))
    }
    val skills by viewModel.serverSkills.lists.collectAsStateWithLifecycle()
    val view = ConnectorsView(library.connectors, toolChanges, partLists, signIn, skills)
    ConnectorsPage(view, ui, onAddingMcp, actions, modifier)
    ConnectorHost(view, ui, onAddingMcp, actions)
    ServerSkillHost(library.connectors, ui, actions.skills)
    // Outside the sheets, which come and go while its question may be open.
    val localNetwork = rememberLocalNetworkGate()
    AddPickerSheets(addingMcp, onAddingMcp, actions)
    ServiceSetupSheets(addingMcp, ServiceSetupHost(setup, localNetwork), onAddingMcp, actions)
    HomeRulesHost(library, ui, actions)
    McpTemplateHost(addingMcp, library, ServiceSetupHost(setup, localNetwork), onAddingMcp, actions)
    SheetFor(setup.takeIf { addingMcp == McpStep.CUSTOM }) { shown ->
        val form = CustomMcpForm(
            localState = rememberSaveable { mutableIntStateOf(0) },
            // Saved across rotation, like the Remote/Local choice.
            nameState = rememberSaveable { mutableStateOf("") },
            urlState = rememberSaveable { mutableStateOf("https://") },
            // A token stays in memory only, never in saved state (#554).
            tokenState = rememberTypedSecret("custom-mcp-token"),
            sentState = rememberSaveable { mutableIntStateOf(CustomMcpForm.BEARER) },
            keyNameState = rememberSaveable { mutableStateOf("") },
            // Its variables' values stay in memory too (#595).
            local = rememberLocalMcpForm(),
        )
        CustomMcpSheet(form, library.linuxInstalled, ServiceSetupHost(shown, localNetwork), onAddingMcp, actions)
    }
    SheetFor(ui.secretFor) { (entry, secretName) ->
        var value by rememberTypedSecret("connector-secret:${entry.connector.id}:$secretName")
        KeySheet(entry to secretName, value, { value = it }, ui, actions)
    }
    ToolReviewHost(library, toolChanges, ui, actions)
    McpSignInSheet(viewModel.consent, onCancel = actions.cancelSignIn)
    SheetFor(ui.removing) { entry -> RemoveConnectorSheet(entry, ui, actions) }
}

/**
 * A connector's leading tile: the logo of the template it was added from (the same lookup and
 * tiles as the Add an MCP server picker), else its first letter.
 */
@Composable
internal fun ConnectorTile(connector: Connector) {
    ConnectorIcon(
        id = McpTemplates.iconId(connector),
        name = connector.shownName,
        contentDescription = when {
            connector.local != null -> stringResource(R.string.library_connectors_icon_local_mcp)
            connector.kind == "mcp" -> stringResource(R.string.library_connectors_icon_mcp)
            else -> stringResource(R.string.library_connectors_icon_connector)
        },
    )
}

/** Asks before something is removed or forgotten for good. */
@Composable
internal fun ConfirmRemove(title: String, body: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ConfirmSheet(title = title, message = body, confirmLabel = action, tone = Tone.Critical, onConfirm = onConfirm, onDismiss = onDismiss)
}

/** The steps of Add an MCP server, saved as a string so they survive rotation. */
internal object McpStep {
    const val PICK = "pick"
    const val CUSTOM = "custom"
    /** The service picker (Add a service). */
    const val SERVICES = "services"
    private const val TEMPLATE = "template:"
    private const val SERVICE = "service:"

    /** A service template's setup sheet, with [address] filled in (Replace key) or empty. */
    fun service(id: String, address: String = "") = "$SERVICE$id\n$address"

    /** The service template id and address of a [service] step. */
    fun serviceId(step: String?): Pair<String, String>? =
        step?.takeIf { it.startsWith(SERVICE) }?.removePrefix(SERVICE)?.let { it.substringBefore('\n') to it.substringAfter('\n', "") }

    fun template(id: String) = TEMPLATE + id

    fun templateId(step: String?): String? = step?.takeIf { it.startsWith(TEMPLATE) }?.removePrefix(TEMPLATE)
}

/** Which connector's key sheet is open, kept as its [listKey] and secret name ([ConnectorsTabState.secretFor]). */
private class SecretForState(
    private val ids: androidx.compose.runtime.MutableState<List<String>?>,
    private val entry: (String) -> ConnectorEntry?,
) : androidx.compose.runtime.MutableState<Pair<ConnectorEntry, String>?> {
    override var value: Pair<ConnectorEntry, String>?
        get() = ids.value?.let { (id, secret) -> entry(id)?.let { it to secret } }
        set(v) { ids.value = v?.let { (e, secret) -> listOf(e.listKey, secret) } }

    override fun component1() = value
    override fun component2(): (Pair<ConnectorEntry, String>?) -> Unit = { value = it }
}
