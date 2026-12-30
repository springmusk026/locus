package dev.locus.feature.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.SideEffect
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.PredictivePages
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.rememberPredictivePages
import dev.locus.core.designsystem.shownChatTitle
import dev.locus.core.designsystem.StoredChatTitles
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.formatDateTime
import dev.locus.core.designsystem.asString
import dev.locus.core.ui.largeFont
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import kotlinx.coroutines.launch
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.search.ChatSearchHit
import dev.locus.core.data.search.Highlighted
import dev.locus.core.data.search.MessageMatch
import dev.locus.core.data.search.SearchQuery
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.FileTypeIcon
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.BottomDock
import dev.locus.core.designsystem.FloatingLayer
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.ChatGlyphs
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusTopBar
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SearchField
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SetupCard
import dev.locus.core.model.SetupItem
import dev.locus.core.designsystem.SideOrBelow
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusDot
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.container
import dev.locus.core.designsystem.rememberBefore
import dev.locus.core.model.SettingsDestination
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.cardSegment
import dev.locus.core.designsystem.color
import dev.locus.core.designsystem.entrance
import dev.locus.core.designsystem.pressable
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.designsystem.shortRelativeTime
import dev.locus.core.designsystem.Shelf
import dev.locus.core.designsystem.ShelfAddCard
import dev.locus.core.designsystem.ShelfCard
import dev.locus.core.model.Role
import dev.locus.core.designsystem.localizedToolActivity
import dev.locus.core.ui.providerName
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

@Composable
fun ConversationsRoute(
    onOpenConversation: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenWorkspace: () -> Unit,
    /** Opens the Workspace on one file (a Recent files row), by its path relative to the workspace. */
    onOpenWorkspaceFile: (String) -> Unit = { onOpenWorkspace() },
    onOpenActivity: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenAnalytics: () -> Unit = {},
    /** Opens a chat at a message (a search result). */
    onOpenMessage: (conversationId: String, messageId: String) -> Unit = { id, _ -> onOpenConversation(id) },
    onOpenProjects: () -> Unit = {},
    onOpenProject: (String) -> Unit = {},
    onNewProject: () -> Unit = {},
    /** Each new value puts the cursor in the ask bar (the quick settings tile; docs/design/android-bridge.md). */
    askFocusKey: Int = 0,
    /** Each new value starts dictation into the ask bar (the Voice shortcut). */
    askListenKey: Int = 0,
    /** Each new value opens the chat search: Ctrl+K pressed beside home, in the chat pane (docs/design/adaptive-layout.md). */
    searchKey: Int = 0,
    /** Chats the user is deleting here: the app closes one that's open beside home. */
    onCloseChats: (Set<String>) -> Unit = {},
    /** The chat open beside home in two panes, whose row is marked; null one screen at a time (docs/design/adaptive-layout.md). */
    openChatId: String? = null,
    /** Settings → Agent identity, where the persona questionnaire lives (a Quick start setup card). */
    onOpenAgentIdentity: () -> Unit = {},
    /** Coding agents (docs/design/external-agents.md): Claude, Codex, Gemini and others in a chat. */
    onOpenAgents: () -> Unit = {},
    /** The terminal with a command typed in (an agent's sign-in after an install from the model sheet). */
    onOpenTerminalCommand: (String) -> Unit = {},
    viewModel: ConversationsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Locus's start window stays until the chats are here (docs/design/app-start.md, "The start window").
    ReportDrawnWhen { state is ConversationsUiState.Ready }
    val settingsLinks = Locus.settings
    val projects by viewModel.projects.collectAsStateWithLifecycle()
    val composer by viewModel.composer.collectAsStateWithLifecycle()
    val remoteModeUntil by viewModel.remoteModeUntil.collectAsStateWithLifecycle()
    val needsYou by viewModel.needsYouFeed.collectAsStateWithLifecycle()
    val offerBackup by viewModel.offerBackup.collectAsStateWithLifecycle()
    // Read only inside the featured card, so a tool call recomposes that card, not the whole list.
    val activeTools = viewModel.activeTools.collectAsStateWithLifecycle()
    val activeTool: (String) -> String? = remember(activeTools) { { id -> activeTools.value[id] } }
    // What a tap on a proposal did, in the one feedback channel.
    val feedback = Locus.feedback
    val resources = androidx.compose.ui.platform.LocalResources.current
    androidx.compose.runtime.LaunchedEffect(viewModel) {
        viewModel.needsYouEvents.collect { (text, tone) -> feedback.show(text.asString(resources), tone) }
    }
    val needsYouActions = remember(viewModel) {
        NeedsYouActions(
            onAnswer = viewModel::answerApproval,
            onApprove = viewModel::approveProposal,
            onDecline = viewModel::declineProposal,
            onDismiss = viewModel::dismissProposal,
            onOpenChat = onOpenConversation,
            onOpenResult = { r -> viewModel.markResultRead(r.taskId); onOpenConversation(r.chatId) },
            onMarkRead = viewModel::markResultRead,
            onMarkAllRead = viewModel::markAllResultsRead,
        )
    }
    val chatLock: ChatLockViewModel = hiltViewModel()
    val locker = rememberChatLocker(chatLock)
    val waitingChats: WaitingChatsViewModel = hiltViewModel()
    val waiting by waitingChats.entries.collectAsStateWithLifecycle()
    // Android 17 blocks LAN providers (Ollama, LM Studio…) until the user allows local network access.
    val localNetwork = dev.locus.core.designsystem.rememberLocalNetworkGate()
    val composerActions = remember(viewModel) {
        ComposerActions(
            setModel = { id, model -> viewModel.setModel(id, model) },
            prepareModels = viewModel::prepareModels,
            toggleFavorite = { viewModel.toggleFavorite(it) },
            changeModels = { id, change -> viewModel.changePickerModels(id, change) },
            reloadModels = viewModel::reloadModels,
            setDefaultProvider = { viewModel.setDefaultProvider(it) },
            setEffort = viewModel::setEffort,
            setPlanMode = viewModel::setPlanMode,
            setToolEnabled = viewModel::setToolEnabled,
            setBudget = viewModel::setBudget,
            setMode = viewModel::setMode,
            onAttach = { viewModel.attach(it) },
            onRemoveAttachment = viewModel::removeAttachment,
            setTemporary = viewModel::setTemporary,
            onTemporaryExplained = viewModel::temporaryExplained,
            // Linux is set up from the Workspace (Files → Linux).
            agents = viewModel.agentActions(AgentPickActions(openAgents = onOpenAgents, openLinux = onOpenWorkspace, openTerminal = onOpenTerminalCommand)),
        )
    }
    // Said after an agent chat's text shortened for storage whose full text is gone, in an export (#677).
    val exportNotKept = stringResource(R.string.chat_export_shortened)
    ConversationsScreen(
        state = state,
        composer = composer,
        composerActions = composerActions,
        prompts = rememberComposerPrompts(hiltViewModel<ComposerPromptsViewModel>(key = "prompts-home")),
        // Home starts chats outside projects, so `@` searches the whole workspace.
        mentions = rememberComposerMentions(hiltViewModel<ComposerMentionsViewModel>(key = "mentions-home"), scope = null),
        projects = projects,
        askFocusKey = askFocusKey,
        askListenKey = askListenKey,
        searchKey = searchKey,
        openChatId = openChatId,
        remoteModeUntil = remoteModeUntil,
        needsYou = needsYou,
        needsYouActions = needsYouActions,
        waiting = waiting,
        activeTool = activeTool,
        offerBackup = offerBackup,
        actions = HomeActions(
            onStart = { text ->
                // A coding agent's chat sends nothing to a model provider, so no local-network check.
                if (composer.settings.agents?.chosen != null) {
                    viewModel.start(text, onOpenConversation)
                } else {
                    localNetwork.run(composer.settings.provider?.baseUrl.orEmpty()) { viewModel.start(text, onOpenConversation) }
                }
            },
            onNewChat = { viewModel.newConversation(onOpenConversation) },
            onOpenConversation = onOpenConversation,
            onOpenMessage = onOpenMessage,
            onDelete = viewModel::delete,
            onPin = viewModel::setPinned,
            // One chat or a selection; a chat open beside home closes as it goes.
            onDeleteChats = { ids -> onCloseChats(ids.toSet()); viewModel.deleteAll(ids) },
            onStageDelete = { ids, host -> viewModel.stageDelete(ids, host).also { onCloseChats(it.toSet()) } },
            unofferedDeletes = viewModel::unofferedDeletes,
            onUndoDelete = viewModel::undoDelete,
            onCommitDelete = viewModel::commitDelete,
            deleteOutcomes = viewModel.deleteOutcomes,
            appLock = chatLock.appLock,
            onPinChats = viewModel::setPinned,
            exportChats = { ids -> viewModel.exportChats(ids, exportNotKept) },
            exportable = viewModel::exportable,
            onSaveExport = if (viewModel.canSaveExports) viewModel::saveExport else null,
            onRename = viewModel::rename,
            onSearch = viewModel::search,
            onOpenSettings = onOpenSettings,
            onOpenAgents = onOpenAgents,
            onOpenLibrary = onOpenLibrary,
            onOpenTasks = onOpenTasks,
            onOpenWorkspace = onOpenWorkspace,
            onOpenWorkspaceFile = onOpenWorkspaceFile,
            onOpenActivity = onOpenActivity,
            onOpenAnalytics = onOpenAnalytics,
            onOpenProjects = onOpenProjects,
            onOpenProject = onOpenProject,
            onNewProject = onNewProject,
            onOpenSetup = { item ->
                when (item) {
                    SetupItem.Identity -> onOpenAgentIdentity()
                    // Linux is installed from the Workspace's Linux card.
                    SetupItem.Linux -> onOpenWorkspace()
                    SetupItem.Ssh -> settingsLinks?.open(SettingsDestination.Ssh) ?: onOpenSettings()
                    SetupItem.Connectors -> settingsLinks?.open(SettingsDestination.Integrations) ?: onOpenSettings()
                }
            },
            onDismissSetup = viewModel::dismissSetup,
            // The import on its own page, with how to get the export; back returns here.
            onImportChats = { settingsLinks?.open(SettingsDestination.ImportChats) ?: onOpenSettings() },
            onDismissImport = viewModel::dismissImportOffer,
            // Backup & restore itself, where both kinds of backup are; back returns here.
            onOpenBackup = { settingsLinks?.open(SettingsDestination.Backup) ?: onOpenSettings() },
            onDismissBackup = viewModel::dismissBackupOffer,
            onSetLocked = { row, locked -> locker.toggle(row.conversation.id, locked, row.redacted) },
            homeShortcut = rememberHomeShortcut(),
        ),
    )
}

internal class HomeActions(
    val onStart: (String) -> Unit,
    val onNewChat: () -> Unit,
    val onOpenConversation: (String) -> Unit,
    val onOpenMessage: (conversationId: String, messageId: String) -> Unit,
    val onDelete: (String) -> Unit,
    val onPin: (String, Boolean) -> Unit,
    val onRename: (String, String) -> Unit,
    val onSearch: (String?) -> Unit,
    val onOpenSettings: () -> Unit,
    /** The Agents screen: coding agents such as Claude and Codex (docs/design/external-agents.md). */
    val onOpenAgents: () -> Unit = {},
    val onOpenLibrary: () -> Unit,
    val onOpenTasks: () -> Unit,
    val onOpenWorkspace: () -> Unit,
    val onOpenActivity: () -> Unit,
    val onOpenAnalytics: () -> Unit,
    val onOpenProjects: () -> Unit = {},
    val onOpenProject: (String) -> Unit = {},
    val onNewProject: () -> Unit = {},
    /** A Recent files row: the Workspace opened on that file. */
    val onOpenWorkspaceFile: (String) -> Unit = {},
    /** A setup card's action: the screen where that step is done (docs/design/onboarding-quick-start.md). */
    val onOpenSetup: (SetupItem) -> Unit = {},
    /** A setup card's close button: that card doesn't come back. */
    val onDismissSetup: (SetupItem) -> Unit = {},
    /** Lock this chat, or remove its lock (docs/design/app-lock.md). */
    val onSetLocked: (ConversationRow, Boolean) -> Unit = { _, _ -> },
    /** The empty Home's import card: Settings → Backup & restore → Import from ChatGPT or Claude (docs/design/import-chats.md). */
    val onImportChats: () -> Unit = {},
    /** The import card's close button: it doesn't come back. */
    val onDismissImport: () -> Unit = {},
    /** The backup reminder: Settings → Backup & restore (docs/design/backup.md). */
    val onOpenBackup: () -> Unit = {},
    /** The backup reminder's close button: it doesn't come back. */
    val onDismissBackup: () -> Unit = {},
    /** All chats' selection (docs/design/chat-selection.md): delete these chats, each as [onDelete] does one; completes with how many went. */
    val onDeleteChats: (Collection<String>) -> kotlinx.coroutines.Deferred<Int> = { kotlinx.coroutines.CompletableDeferred(it.size) },
    /**
     * An undoable delete (docs/design/chat-selection.md): hides these chats and returns those hidden, their Undo offered
     * on the given snackbar host; a chat open beside home closes. The view model commits them when the message goes away
     * ([onCommitDelete]), or after a minute if it was lost; [onUndoDelete] brings them back.
     */
    val onStageDelete: (ids: Collection<String>, host: Any) -> List<String> = { ids, _ -> ids.toList() },
    /**
     * Deletes still in their undo window whose message the given snackbar host never showed (it went with an earlier
     * one: Back finished the activity, a rotation), one list per delete; each now counts as offered there (#712).
     */
    val unofferedDeletes: suspend (host: Any) -> List<List<String>> = { emptyList() },
    /** Brings staged chats back, untouched; returns those that came back (none if they were deleted already). */
    val onUndoDelete: (Collection<String>) -> Set<String> = { it.toSet() },
    /** Commits staged chats that were not undone now; completes with how many went. */
    val onCommitDelete: (Collection<String>) -> kotlinx.coroutines.Deferred<Int> = { kotlinx.coroutines.CompletableDeferred(it.size) },
    /** Commits that kept chats (they started working, or were opened) or failed some, for a message. */
    val deleteOutcomes: kotlinx.coroutines.flow.Flow<DeleteOutcome> = kotlinx.coroutines.flow.emptyFlow(),
    /** Asks for the device unlock before a locked chat is deleted or exported; null where that isn't offered (previews, tests). */
    val appLock: dev.locus.core.data.lock.AppLock? = null,
    /** Pin (true) or unpin these chats. */
    val onPinChats: (Collection<String>, Boolean) -> Unit = { _, _ -> },
    /** The chats to export, as files are made from them; locked ones this session hasn't unlocked never come back. */
    val exportChats: suspend (List<String>) -> List<ChatToExport> = { emptyList() },
    /** Saves a chat's export into the workspace and returns its path; null where saving isn't offered. */
    val onSaveExport: (suspend (id: String, name: String, file: java.io.File) -> String)? = null,
    /** Of these chats, those an export may still hand on now (a lock may have come on while the files were made). */
    val exportable: (Collection<String>) -> Set<String> = { it.toSet() },
    /** A chat's "Add to home screen" (docs/design/android-bridge.md); null where it isn't offered. */
    val homeShortcut: HomeShortcut? = null,
)

/** The All chats filter value for chats outside any project. */
private const val NO_PROJECT = ":no-project"

/** How many chats home shows before "All chats" takes over. */
private const val HOME_RECENT = 5
private const val HOME_PINNED = 3

/** Projects on home's shelf; All lists every one. */
private const val HOME_PROJECTS = 8

/** Scheduled runs are titled this way by TaskWorker; their news reaches home as the task result card. */
private val ConversationRow.isScheduledRun get() = conversation.title.startsWith(StoredChatTitles.SCHEDULED)

/** The chat's title (Locus's own stored ones in the app's language), or "Locked chat" while it's hidden (docs/design/app-lock.md). */
@Composable
internal fun ConversationRow.shownTitle(): String = if (redacted) stringResource(R.string.chat_lock_hidden_title) else shownChatTitle(conversation.title)

/** A locked chat leads with the padlock instead of its model's logo. */
@Composable
private fun ChatLeading(row: ConversationRow) {
    val agent = row.agent
    when {
        row.locked -> IconTile(LocusIcons.Lock, size = IconSize.tile, contentDescription = stringResource(R.string.chat_lock_locked_description))
        // A coding agent's chat: its logo where a Locus chat shows its provider (docs/design/unified-agent-chats.md).
        agent != null -> dev.locus.feature.chat.agents.AgentLogo(agent.id, size = IconSize.tile)
        else -> ProviderBadge(row.providerName, row.providerUrl, row.onDevice, size = IconSize.tile, model = row.model)
    }
}

/** This screen's pages, by depth: All chats opens over Home. */
private enum class HomePage { Home, AllChats }

/** [state] as it last was without a search; loading while there was none (recreated with a search open), never the matches as if they were Home. */
@Composable
private fun rememberUnsearched(state: ConversationsUiState): ConversationsUiState {
    val last = remember { arrayOf<ConversationsUiState>(ConversationsUiState.Loading) }
    if ((state as? ConversationsUiState.Ready)?.query.isNullOrBlank()) last[0] = state
    return last[0]
}

/**
 * Home is one calm overview (status, the active chat, a launcher strip, a few recent chats and
 * files, the ask bar). Everything else lives one tap away: the full chat list is a second mode of
 * this screen with search, pinned on top and date sections.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationsScreen(
    state: ConversationsUiState,
    actions: HomeActions,
    composer: HomeComposer = HomeComposer(),
    composerActions: ComposerActions = ComposerActions(),
    projects: List<HomeProject> = emptyList(),
    askFocusKey: Int = 0,
    askListenKey: Int = 0,
    /** Each new value opens the chat search ([SearchOnKey]). */
    searchKey: Int = 0,
    /** The chat open beside home in two panes: its row, on home and in All chats, is marked as selected. */
    openChatId: String? = null,
    /** When Telegram remote mode switches off; null while it's off. */
    remoteModeUntil: Long? = null,
    /** Saved prompts in the ask bar (docs/design/saved-prompts.md); null where they aren't offered. */
    prompts: ComposerPrompts? = null,
    /** The ask bar's `@` list of the workspace's files; null where it isn't offered. */
    mentions: ComposerMentions? = null,
    /** What needs the user (docs/design/needs-you.md); empty shows nothing. */
    needsYou: dev.locus.core.data.needsyou.NeedsYouFeed = dev.locus.core.data.needsyou.NeedsYouFeed(),
    needsYouActions: NeedsYouActions = NeedsYouActions(),
    /** The time proposals' expiry is shown against; screenshots fix it. */
    now: Long = System.currentTimeMillis(),
    /** Chats waiting for the user, oldest first, for the "questions waiting" banner. */
    waiting: List<WaitingEntry> = emptyList(),
    /** The tool a running chat is using right now, by chat id, for the featured card; null when none. */
    activeTool: (String) -> String? = { null },
    /** Enough chats to lose and never a backup: Home may remind the user ([homeOffer]). */
    offerBackup: Boolean = false,
) {
    var pendingRename by remember { mutableStateOf<ConversationRow?>(null) }
    var allChats by rememberSaveable { mutableStateOf(false) }
    var focusSearch by rememberSaveable { mutableStateOf(false) }
    // All chats' selection (docs/design/chat-selection.md), kept across rotation and process death.
    var selected by rememberSaveable(stateSaver = SelectionSaver) { mutableStateOf(emptySet<String>()) }
    // The chats to export, not their plan: the plan is made from the rows as they are, so it follows an unlock.
    var pendingExport by remember { mutableStateOf<List<String>?>(null) }
    val deletion = rememberChatDeletion(actions, onStart = { selected = emptySet() })
    val ready = state as? ConversationsUiState.Ready
    val rowActions = RowActions(
        open = { actions.onOpenConversation(it.conversation.id) },
        openAt = { row, messageId -> actions.onOpenMessage(row.conversation.id, messageId) },
        pin = { actions.onPin(it.conversation.id, !it.conversation.pinned) },
        rename = { pendingRename = it },
        delete = { deletion.request(deletePlan(listOf(it)), it) },
        // Only where the phone has a screen lock to ask with; a locked chat can always have its lock removed.
        lock = { row -> if (ready?.chatLockAvailable == true || row.locked) actions.onSetLocked(row, !row.locked) },
        lockAvailable = ready?.chatLockAvailable == true,
        // Home's menu: All chats opens with this chat selected.
        select = { row -> selected = setOf(row.conversation.id); focusSearch = false; allChats = true },
        homeShortcut = actions.homeShortcut,
        openId = openChatId,
    )
    val closeAll = { allChats = false; focusSearch = false; selected = emptySet(); actions.onSearch(null) }
    val openSearch = { allChats = true; focusSearch = true; actions.onSearch("") }
    SearchOnKey(searchKey) { if (ready != null && ready.rows.isNotEmpty()) openSearch() }

    // Home never shows a search's results: it peeks in under one, and the search ends a moment after All chats closes.
    val home = rememberUnsearched(state)
    val page = if (allChats) HomePage.AllChats else HomePage.Home
    val pages = rememberPredictivePages(page, previous = HomePage.Home.takeIf { allChats }, onBack = closeAll)
    PredictivePages(
        pages, page, live = if (allChats) state else home, depth = { it.ordinal }, previous = HomePage.Home.takeIf { allChats }, under = home,
    ) { shownPage, shown ->
        val ready = shown as? ConversationsUiState.Ready
        if (shownPage == HomePage.AllChats) {
            if (ready == null) return@PredictivePages LoadingState()
            val feedback = Locus.feedback
            val resources = androidx.compose.ui.platform.LocalResources.current
            val selection = ChatsSelection(
                ids = selected,
                onChange = { change -> selected = change(selected) },
                onPin = { rows ->
                    val pin = rows.pinsAll()
                    actions.onPinChats(rows.map { it.conversation.id }, pin)
                    feedback.show(resources.getQuantityString(if (pin) R.plurals.chat_select_pinned else R.plurals.chat_select_unpinned, rows.size, rows.size))
                    selected = emptySet()
                },
                onExport = { rows -> pendingExport = rows.map { it.conversation.id } },
                onDelete = { rows -> deletion.request(deletePlan(rows), null) },
            )
            AllChats(ready, focusSearch, rowActions, onSearch = actions.onSearch, onBack = closeAll, projects = projects.map { it.project }, selection = selection)
        } else {
            // Chats, Needs you and coding-agent chats need no model provider, so Home shows them without one (#551).
            LocusScreen(
                stringResource(R.string.chat_brand),
                status = if (ready != null) ({ HomeStatus(ready, needsYou.count) }) else null,
                actions = {
                    if (ready != null && ready.rows.isNotEmpty()) {
                        IconButton(onClick = openSearch) { Icon(LocusIcons.Search, contentDescription = stringResource(R.string.chat_home_search)) }
                    }
                    IconButton(onClick = actions.onOpenAgents) { Icon(LocusIcons.Code, contentDescription = stringResource(R.string.chat_home_agents)) }
                    IconButton(onClick = actions.onOpenSettings) { Icon(LocusIcons.Settings, contentDescription = stringResource(R.string.chat_home_settings)) }
                },
                // A hardware keyboard's Ctrl+K is the search button (docs/design/adaptive-layout.md).
                modifier = Modifier.searchOnCtrlK(available = { ready != null && ready.rows.isNotEmpty() }, onSearch = openSearch),
                bottomBar = {
                    // Without a provider the bar can still start a coding agent's chat, where agents are offered.
                    if (ready != null && (ready.hasProvider || composer.settings.agents != null)) {
                        AskBar(
                            composer, composerActions, onStart = actions.onStart, focusKey = askFocusKey, listenKey = askListenKey, prompts = prompts, mentions = mentions,
                            agentOnly = !ready.hasProvider,
                        )
                    }
                },
            ) { padding ->
                when {
                    ready == null -> LoadingState(Modifier.padding(padding))
                    else -> HomeList(
                        ready, padding, actions, rowActions, onAllChats = { allChats = true; focusSearch = false }, projects = projects, remoteModeUntil = remoteModeUntil,
                        needsYou = needsYou, needsYouActions = needsYouActions, now = now, waiting = waiting, activeTool = activeTool, onStarters = prompts?.openStarters,
                        offerBackup = offerBackup,
                    )
                }
            }
        }
    }

    SheetFor(pendingExport) { ids ->
        ExportSelectedChats(
            plan = exportPlan(ready?.rows.orEmpty().selectedOf(ids.toSet())),
            actions = actions,
            canUnlock = ready?.chatLockAvailable == true,
            onDone = { selected = emptySet() },
            onDismiss = { pendingExport = null },
        )
    }
    SheetFor(pendingRename) { row ->
        var title by rememberSaveable(row.conversation.id) { mutableStateOf(row.conversation.title) }
        LocusSheet(
            title = stringResource(R.string.chat_home_rename_title),
            onDismiss = { pendingRename = null },
            action = stringResource(R.string.chat_home_rename_save),
            actionEnabled = title.isNotBlank(),
            onAction = { actions.onRename(row.conversation.id, title); pendingRename = null },
        ) {
            ProseField(
                value = title,
                onValueChange = { title = it },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (title.isNotBlank()) { actions.onRename(row.conversation.id, title); pendingRename = null } }),
            )
        }
    }
}

/** All chats' selection (docs/design/chat-selection.md): the ids, and what the selection bar's actions do with the rows. */
internal class ChatsSelection(
    val ids: Set<String>,
    /** Changes the selection as it stands when applied, so two quick taps both count. */
    val onChange: ((Set<String>) -> Set<String>) -> Unit,
    val onPin: (List<ConversationRow>) -> Unit,
    val onExport: (List<ConversationRow>) -> Unit,
    val onDelete: (List<ConversationRow>) -> Unit,
)

/** How a row in All chats takes part in a selection. */
internal class RowSelection(val selecting: Boolean, val selected: Boolean, val toggle: () -> Unit)

/** One line under the title answering "what's happening right now?", most urgent first. */
@Composable
private fun HomeStatus(state: ConversationsUiState.Ready, needsYou: Int = 0) {
    val approvals = state.rows.count { it.needsApproval }
    val running = state.rows.count { it.running }
    when {
        // Everything Needs you lists (approvals, questions, proposals, unread results), counted once.
        needsYou > 0 -> WrappingStatusLine(pluralStringResource(R.plurals.chat_home_needs_you, needsYou, needsYou), Tone.Caution)
        // Wraps rather than cutting "needs your approval" at a large font.
        approvals > 0 -> WrappingStatusLine(pluralStringResource(R.plurals.chat_home_needs_approval, approvals, approvals), Tone.Caution)
        running > 0 -> WorkingStatusLine(pluralStringResource(R.plurals.chat_home_working, running, running), maxLines = 2)
        !state.hasProvider -> StatusLine(stringResource(R.string.chat_home_no_model), Tone.Neutral)
        else -> {
            val model = state.defaultModel
            StatusLine(if (model != null) stringResource(R.string.chat_home_ready_model, model.model.takeIf { it.isNotBlank() }?.let { dev.locus.core.model.ModelNames.display(it, model.name) } ?: providerName(model.providerName)) else stringResource(R.string.chat_home_ready), Tone.Neutral)
        }
    }
}

@Composable
private fun HomeList(
    state: ConversationsUiState.Ready,
    padding: PaddingValues,
    actions: HomeActions,
    rowActions: RowActions,
    onAllChats: () -> Unit,
    projects: List<HomeProject> = emptyList(),
    remoteModeUntil: Long? = null,
    needsYou: dev.locus.core.data.needsyou.NeedsYouFeed = dev.locus.core.data.needsyou.NeedsYouFeed(),
    needsYouActions: NeedsYouActions = NeedsYouActions(),
    now: Long = System.currentTimeMillis(),
    waiting: List<WaitingEntry> = emptyList(),
    activeTool: (String) -> String? = { null },
    /** Opens the starter prompts, offered while Home has no chats; null where prompts aren't offered. */
    onStarters: (() -> Unit)? = null,
    offerBackup: Boolean = false,
) {
    // The chat that needs the user most, featured on top while it's active. Once Needs you lists what's waiting
    // (answerable there), the featured card is the chat that's working.
    val featured = (if (needsYou.waiting.isEmpty()) state.rows.firstOrNull { it.needsApproval } else null)
        ?: state.rows.firstOrNull { it.running && !it.needsApproval }
    // The banner counts the chats waiting beyond the one the featured card already shows waiting for an approval.
    // Under that card it says "2 more chats…". Needs you already lists every waiting chat, so while it does, no banner.
    val waitingBanner = remember(waiting, featured, needsYou.waiting.isEmpty()) {
        if (needsYou.waiting.isNotEmpty()) null
        else waitingBanner(waiting, exclude = setOfNotNull(featured?.takeIf { it.needsApproval }?.conversation?.id), sayMore = true)
    }
    val offer = homeOffer(state, offerBackup, waiting = needsYou.asksUser() || waitingBanner != null || featured?.needsApproval == true)
    val pinned = state.rows.filter { it !== featured && it.conversation.pinned }
    // Scheduled runs stay out of Recent: the task result card carries their news, All chats keeps them.
    val recent = state.rows.filter { it !== featured && !it.conversation.pinned && !it.isScheduledRun }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = rememberHomeListState(above = listOf(!state.hasProvider, remoteModeUntil != null, featured != null, waitingBanner != null)),
        contentPadding = PaddingValues(
            start = Spacing.lg,
            end = Spacing.lg,
            top = padding.calculateTopPadding() + Spacing.sm,
            bottom = padding.calculateBottomPadding() + Spacing.lg,
        ),
    ) {
        // No model provider: one card says so on top, and everything that needs none stays below it (#551).
        if (!state.hasProvider) item(key = "connect") { ConnectModelCard(actions, Modifier.padding(bottom = Spacing.md)) }
        // Remote mode keeps a connection to Telegram open (battery), so home says so while it's on.
        remoteModeUntil?.let { until -> item(key = "remote-mode") { RemoteModeStatus(until, Modifier.padding(bottom = Spacing.md)) } }
        featured?.let { row ->
            item(key = "featured") { ActiveChatCard(row, activeTool, onClick = { rowActions.open(row) }, modifier = Modifier.animateItem().padding(bottom = Spacing.md)) }
        }
        // Other chats waiting for the user: one compact card that opens the one waiting longest.
        waitingBanner?.let { banner ->
            item(key = "waiting") { WaitingChatsBanner(banner, actions.onOpenConversation, Modifier.animateItem().padding(bottom = Spacing.md)) }
        }
        item(key = "launcher") { Launcher(state.counts, actions, Modifier.entrance(0)) }
        // What needs the user, from every chat and every scheduled or triggered run (docs/design/needs-you.md).
        needsYouSection(needsYou, needsYouActions, now)
        item(key = "projects") { ProjectsStrip(projects, actions, Modifier.entrance(1)) }
        // One card at a time: the backup reminder, or the next step Quick start skipped (its eyebrow says how many are left).
        offer?.let { card ->
            item(key = "setup") {
                val place = Modifier.animateItem().padding(top = Spacing.md).entrance(1)
                when (card) {
                    HomeOffer.Backup -> BackupOfferCard(actions, place)
                    is HomeOffer.Setup -> HomeSetupCard(card.item, card.left, actions, place)
                }
            }
        }
        // Unread results are in Needs you; the latest-result card is for when there's nothing new there.
        state.counts.latestResult?.takeIf { needsYou.results.isEmpty() }?.let { result ->
            item(key = "task-result") { TaskResultCard(result, actions.onOpenTasks, Modifier.padding(top = Spacing.md).entrance(1)) }
        }
        if (pinned.isNotEmpty()) {
            item(key = "pinned-label") { SectionLabel(stringResource(R.string.chat_home_pinned)) }
            item(key = "pinned") { ChatGroup(pinned.take(HOME_PINNED), rowActions, Modifier.entrance(2)) }
        }
        if (state.rows.isNotEmpty()) {
            // No header action: the "All chats" row under the group already leads to every chat, with the count.
            item(key = "recent-label") { SectionLabel(stringResource(R.string.chat_home_recent)) }
            item(key = "recent") {
                ChatGroup(recent.take(HOME_RECENT), rowActions, Modifier.entrance(2), footer = { AllChatsRow(state.rows.size, onAllChats) })
            }
        }
        if (state.counts.recentFiles.isNotEmpty()) {
            item(key = "files-label") { SectionLabel(stringResource(R.string.chat_home_recent_files), action = stringResource(R.string.chat_home_all), onAction = actions.onOpenWorkspace) }
            item(key = "files") { RecentFiles(state, actions.onOpenWorkspaceFile, Modifier.entrance(3)) }
        }
        // With no model yet, the connect card is the whole first-run page: starters and "ask anything" need one.
        if (state.rows.isEmpty() && state.hasProvider) emptyHomeItems(state.offerImport, actions, onStarters)
    }
}

/**
 * Home's scroll place. A list keeps to the item it shows first, so at the top a card that comes in [above] the launcher would
 * be out of sight, and the list one item down once it's gone. When what is [above] changes, a list at its top stays there.
 */
@Composable
private fun rememberHomeListState(above: List<Boolean>): LazyListState {
    val list = rememberLazyListState()
    val seen = remember { arrayOf(above) }
    // After composing and before the list is laid out, so the change never shows out of place.
    SideEffect {
        val atTop = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0
        if (seen[0] != above && atTop && !list.isScrollInProgress) list.requestScrollToItem(0)
        seen[0] = above
    }
    return list
}

/** "Connect a model": straight to Settings → Models, where providers are added; back returns here. Stays until one is. */
@Composable
private fun ConnectModelCard(actions: HomeActions, modifier: Modifier = Modifier) {
    val settings = Locus.settings
    SetupCard(
        title = stringResource(R.string.chat_home_connect_title),
        body = stringResource(R.string.chat_home_connect_body),
        icon = LocusIcons.Plug,
        action = stringResource(R.string.chat_home_choose_model),
        onAction = { settings?.open(SettingsDestination.Models) ?: actions.onOpenSettings() },
        onDismiss = null,
        modifier = modifier,
    )
}

/**
 * Home with no chats yet: the import offer, while it stands, starter prompts by role (docs/design/saved-prompts.md),
 * and the note that there are none.
 */
private fun LazyListScope.emptyHomeItems(offerImport: Boolean, actions: HomeActions, onStarters: (() -> Unit)? = null) {
    // Someone switching from ChatGPT or Claude: their history, offered while Home has no chats.
    if (offerImport) {
        item(key = "import") {
            SetupCard(
                title = stringResource(R.string.chat_home_import_title),
                body = stringResource(R.string.chat_home_import_body),
                icon = LocusIcons.Chats,
                action = stringResource(R.string.chat_home_import_action),
                onAction = actions.onImportChats,
                onDismiss = actions.onDismissImport,
                modifier = Modifier.animateItem().padding(top = Spacing.md).entrance(2),
            )
        }
    }
    // What Locus is for, by what the user does: prompts to add, which `/` then offers in the ask bar.
    onStarters?.let { open ->
        item(key = "starters") {
            LocusCard(Modifier.animateItem().padding(top = Spacing.md).entrance(2), onClick = open) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconTile(LocusIcons.Sparkle, size = IconSize.tile, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = Spacing.md)) {
                        Text(stringResource(R.string.chat_home_starters_title), style = LocusType.cardTitle)
                        SupportingText(stringResource(R.string.chat_home_starters_body), style = LocusType.rowSupporting)
                    }
                    RowChevron()
                }
            }
        }
    }
    item(key = "first") {
        // On the same edge as the cards' text, like every note on the page.
        SectionNote(
            stringResource(R.string.chat_home_no_chats),
            Modifier.padding(top = Spacing.xl).entrance(2),
        )
    }
}

/** "Telegram remote on until 14:30", until then; tapping it opens Settings → Integrations, where it's switched off. */
@Composable
private fun RemoteModeStatus(until: Long, modifier: Modifier = Modifier) {
    val on by rememberBefore(until)
    if (!on) return
    val time = android.text.format.DateFormat.getTimeFormat(androidx.compose.ui.platform.LocalContext.current).format(java.util.Date(until))
    val settings = Locus.settings
    LocusChip(
        stringResource(R.string.chat_home_remote_on, time),
        modifier,
        tone = Tone.Live,
        dot = true,
        onClick = settings?.let { { it.open(SettingsDestination.Integrations) } },
        contentDescription = stringResource(R.string.chat_home_remote_description, time),
    )
}

@Composable
private fun ChatGroup(rows: List<ConversationRow>, actions: RowActions, modifier: Modifier = Modifier, footer: (@Composable () -> Unit)? = null) {
    CardGroup(modifier) {
        rows.forEachIndexed { i, row ->
            if (i > 0) GroupDivider(inset = Insets.iconRow)
            ConversationRowItem(row, actions)
        }
        if (footer != null) {
            if (rows.isNotEmpty()) GroupDivider(inset = 0.dp)
            footer()
        }
    }
}

/** The way into every chat (search, pinned, by date), at the foot of Recent. */
@Composable
private fun AllChatsRow(total: Int, onClick: () -> Unit) {
    ListRow(
        title = stringResource(R.string.chat_home_all_chats),
        onClick = onClick,
        leading = { IconTile(LocusIcons.Chats) },
        trailing = {
            SupportingText("$total", style = LocusType.label)
            RowChevron()
        },
    )
}

@Composable
private fun RecentFiles(state: ConversationsUiState.Ready, onOpen: (path: String) -> Unit, modifier: Modifier = Modifier) {
    val workspaceLabel = stringResource(R.string.chat_home_workspace)
    CardGroup(modifier) {
        state.counts.recentFiles.forEachIndexed { i, f ->
            if (i > 0) GroupDivider(inset = Insets.iconRow)
            ListRow(
                title = f.name,
                onClick = { onOpen(f.path) },
                leading = { FileTypeIcon(f.name, isDirectory = false, size = IconSize.tile) },
                meta = {
                    SupportingText("${f.path.substringBeforeLast('/', "").ifEmpty { workspaceLabel }} · ${relativeTime(f.modified)}", maxLines = 1)
                },
            )
        }
    }
}

/** The featured card: the chat that's running or waiting on the user, with what it's doing now. */
@Composable
private fun ActiveChatCard(row: ConversationRow, activeTool: (String) -> String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tool = activeTool(row.conversation.id)
    val tone = if (row.needsApproval) Tone.Caution else Tone.Live
    // The tone's outline and status line carry the state; no glow on top.
    LocusCard(modifier, onClick = onClick, outline = tone.color().copy(alpha = Emphasis.toneOutline)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChatLeading(row)
            Column(Modifier.weight(1f).padding(start = Spacing.md)) {
                Text(row.shownTitle(), style = LocusType.cardTitle.directedBy(row.shownTitle()), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (row.needsApproval) {
                    WrappingStatusLine(stringResource(R.string.chat_home_waiting_approval), tone)
                } else {
                    WorkingStatusLine(tool?.let { localizedToolActivity(it) } ?: stringResource(R.string.chat_home_thinking), maxLines = 2)
                }
            }
            Icon(LocusIcons.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private data class Door(val label: String, val icon: ImageVector, val onClick: () -> Unit, val description: String, val attention: Boolean = false)

/**
 * The rest of the app in one quiet row of five doors. Only something that needs the user gets a
 * mark (a caution dot); the details are one tap away.
 */
@Composable
private fun Launcher(counts: HomeCounts, actions: HomeActions, modifier: Modifier = Modifier) {
    val doors = listOf(
        Door(
            stringResource(R.string.chat_home_library), LocusIcons.Library, actions.onOpenLibrary,
            listOfNotNull(
                stringResource(R.string.chat_home_library),
                counts.memories.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.chat_home_notes, it, it) },
                counts.skills.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.chat_home_skills, it, it) },
                counts.toReview.takeIf { it > 0 }?.let { stringResource(R.string.chat_home_to_review, it) },
            ).joinToString(", "),
            attention = counts.toReview > 0,
        ),
        Door(
            stringResource(R.string.chat_home_tasks), LocusIcons.Clock, actions.onOpenTasks,
            when {
                counts.tasksTotal == 0 -> stringResource(R.string.chat_home_tasks_none)
                counts.tasksActive == 0 -> stringResource(R.string.chat_home_tasks_paused)
                else -> pluralStringResource(R.plurals.chat_home_tasks_scheduled, counts.tasksActive, counts.tasksActive)
            },
        ),
        Door(stringResource(R.string.chat_home_files), LocusIcons.Folder, actions.onOpenWorkspace, stringResource(R.string.chat_home_files_description)),
        Door(stringResource(R.string.chat_home_activity), LocusIcons.Activity, actions.onOpenActivity, stringResource(R.string.chat_home_activity_description)),
        Door(stringResource(R.string.chat_home_insights), ChatGlyphs.Chart, actions.onOpenAnalytics, stringResource(R.string.chat_home_insights_description)),
    )
    val tile = Modifier
        .clip(MaterialTheme.shapes.medium)
        .background(Locus.colors.card)
        .border(Stroke.hairline, Locus.colors.hairline, MaterialTheme.shapes.medium)
    val icon = @Composable { d: Door ->
        Box {
            Icon(d.icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(IconSize.medium))
            if (d.attention) StatusDot(Tone.Caution, Modifier.align(Alignment.TopEnd).offset(x = Spacing.xs, y = -Spacing.xxs))
        }
    }
    if (largeFont()) {
        // At a large font five labels can't share one row: two to a row, icon beside its label.
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            doors.chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    pair.forEach { d ->
                        Row(
                            Modifier.weight(1f).then(tile).pressable(d.onClick)
                                .semantics(mergeDescendants = true) { contentDescription = d.description }
                                .padding(Spacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                        ) {
                            icon(d)
                            Text(d.label, style = LocusType.chip, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (pair.size == 1) Box(Modifier.weight(1f))
                }
            }
        }
        return
    }
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        doors.forEach { d ->
            Column(
                Modifier.weight(1f)
                    .then(tile)
                    .pressable(d.onClick)
                    .semantics(mergeDescendants = true) { contentDescription = d.description }
                    .padding(vertical = Spacing.md, horizontal = Spacing.xs),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                icon(d)
                Text(d.label, style = LocusType.chip, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * A chat in a list. Tap opens; long-press (or the menu button, where [showMenuButton]) offers pin,
 * rename and delete.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ConversationRowItem(
    row: ConversationRow,
    actions: RowActions,
    showMenuButton: Boolean = false,
    hit: ChatSearchHit? = null,
    /** In All chats: long-press selects, and while chats are selected a tap toggles this one. */
    selection: RowSelection? = null,
) {
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    // Where the list selects, long-press selects (Material's contextual selection); the menu stays on its button.
    val longPressLabel = stringResource(if (selection != null) R.string.chat_select_action else R.string.chat_home_options)
    val longPress = {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        if (selection != null) selection.toggle() else menu = true
    }
    val active = selection?.takeIf { it.selecting }
    val selecting = active != null
    val selectedText = stringResource(if (selection?.selected == true) R.string.chat_select_selected else R.string.chat_select_not_selected)
    // Only where a menu is reachable: while selecting, or in a list whose long-press selects and that shows no ⋮, there's none.
    val rowActions = chatRowCustomActions(row, actions, selecting = selecting || (selection != null && !showMenuButton))
    Box {
        ListRow(
            title = row.shownTitle(),
            modifier = if (active != null) {
                Modifier
                    .then(if (active.selected) Modifier.background(Tone.Brand.container()) else Modifier)
                    .toggleable(value = active.selected, role = androidx.compose.ui.semantics.Role.Checkbox, onValueChange = { active.toggle() })
                    .semantics { stateDescription = selectedText }
            } else {
                Modifier
                    .combinedClickable(
                        onClick = { hit?.message?.let { actions.openAt(row, it.id) } ?: actions.open(row) },
                        onLongClick = longPress,
                        onLongClickLabel = longPressLabel,
                    )
                    .semantics {
                        onLongClick(label = longPressLabel) { longPress(); true }
                        if (rowActions.isNotEmpty()) customActions = rowActions
                    }
            },
            // Beside home, the chat open in the other pane; while chats are being selected, their checks say what's what.
            selected = active == null && actions.openId == row.conversation.id,
            leading = { if (selection?.selected == true) SelectedMark() else ChatLeading(row) },
            meta = {
                val match = hit?.message
                when {
                    match != null -> SearchMatch(match, row.agent?.name)
                    row.needsApproval -> StatusLine(stringResource(R.string.chat_home_needs_your_approval), Tone.Caution)
                    row.running -> WorkingStatusLine(stringResource(R.string.chat_home_working_status))
                    row.interrupted -> StatusLine(stringResource(R.string.chat_home_stopped_early), Tone.Caution)
                    // Unsent text left in the chat's composer (#319), on one line; "Quote" for quotes alone (docs/design/quote-reply.md).
                    row.draft != null -> SupportingText(
                        stringResource(R.string.chat_home_draft, row.draft.replace(Regex("\\s+"), " ").trim().ifEmpty { stringResource(R.string.chat_home_draft_quote) }),
                        maxLines = 1,
                    )
                    row.imported != null -> SupportingText(
                        stringResource(R.string.chat_imported_row_meta, row.imported!!.displayName, relativeTime(row.conversation.updatedAt)),
                        maxLines = 1,
                    )
                    else -> SupportingText(
                        listOf(
                            relativeTime(row.conversation.updatedAt),
                            when {
                                row.agent != null -> row.agent.name
                                row.isScheduledRun -> stringResource(R.string.chat_home_scheduled_task)
                                else -> providerName(row.providerName)
                            },
                        )
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        maxLines = 1,
                    )
                }
            },
            trailing = if (showMenuButton && !selecting) {
                {
                    IconButton(onClick = { menu = true }) {
                        Icon(LocusIcons.More, contentDescription = stringResource(R.string.chat_home_options), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else {
                null
            },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, modifier = Modifier.align(Alignment.TopEnd)) {
            ChatRowMenuItems(row, actions, close = { menu = false })
        }
    }
}

/**
 * Under a search result's title: the matching words of its newest matching message, then whose and when. [agentName]:
 * an agent chat's agent, who wrote its replies.
 */
@Composable
private fun SearchMatch(match: MessageMatch, agentName: String? = null) {
    SupportingText(match.snippet.annotated(), style = LocusType.rowSupporting, maxLines = 3)
    SupportingText(
        listOfNotNull(
            if (match.role == Role.USER) stringResource(R.string.chat_home_you) else agentName ?: stringResource(R.string.chat_brand),
            relativeTime(match.createdAt),
            stringResource(R.string.chat_home_other_branch).takeUnless { match.onShownBranch },
        ).joinToString(" · "),
        maxLines = 2,
    )
}

/** The snippet with its matches in the text colour, semibold, on a light wash of the accent. */
@Composable
private fun Highlighted.annotated(): AnnotatedString {
    val style = SpanStyle(
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.SemiBold,
        background = Tone.Brand.container(),
    )
    return remember(this, style) {
        buildAnnotatedString {
            append(text)
            matches.forEach { addStyle(style, it.first, it.last + 1) }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// All chats
// ---------------------------------------------------------------------------------------------

/**
 * Every chat, built for hundreds: a search field on top, pinned first, then date sections
 * (Today, Yesterday, Previous 7 days, Previous 30 days, then by month). Each row is its own slice
 * of the section's card so the list stays lazy.
 */
@Composable
private fun AllChats(
    state: ConversationsUiState.Ready,
    focusSearch: Boolean,
    actions: RowActions,
    onSearch: (String?) -> Unit,
    onBack: () -> Unit,
    projects: List<dev.locus.core.model.Project> = emptyList(),
    /** Selecting several chats (docs/design/chat-selection.md); null where the list doesn't offer it. */
    selection: ChatsSelection? = null,
) {
    val query = state.query.orEmpty()
    val searching = query.isNotBlank()
    // The project filter: null shows every chat, NO_PROJECT those outside projects, else one project's.
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    val shown = remember(state, filter) {
        val rows = when (filter) {
            null -> state.rows
            NO_PROJECT -> state.rows.filter { it.conversation.projectId == null }
            else -> state.rows.filter { it.conversation.projectId == filter }
        }
        state.copy(rows = rows)
    }
    @Suppress("NAME_SHADOWING") val state = shown
    val selected = selection?.ids.orEmpty()
    val selecting = selected.isNotEmpty()
    // The selection follows what's shown: a chat deleted, filtered out or no longer found leaves it. Not while a
    // search's results are on their way, when nothing is shown for a moment.
    if (selection != null && selecting && !state.searchPending) {
        val kept = selected.within(state.rows)
        if (kept != selected) androidx.compose.runtime.SideEffect { selection.onChange { it.within(state.rows) } }
    }
    // Back ends the selection first, then leaves All chats.
    BackHandler(enabled = selecting) { selection?.onChange { emptySet() } }
    val rowSelection: (ConversationRow) -> RowSelection? = { row ->
        selection?.let { sel -> RowSelection(selecting, row.conversation.id in selected) { sel.onChange { it.toggled(row.conversation.id) } } }
    }
    // Search results keep their own order (newest match first) instead of date sections.
    val locale = androidx.compose.ui.platform.LocalResources.current.configuration.locales[0]
    val sections = remember(state.rows, searching, locale) { if (searching) emptyList() else chatSections(state.rows, includePinned = true, locale = locale) }
    val titlesOnly = remember(query) { searching && SearchQuery.parse(query).match == null }
    LocusScreen(
        title = stringResource(R.string.chat_home_chats_title),
        topBar = {
            if (selection != null && selecting) {
                val rows = state.rows.selectedOf(selected)
                SelectionTopBar(
                    count = selected.size,
                    allSelected = state.rows.all { it.conversation.id in selected },
                    pins = rows.pinsAll(),
                    actions = SelectionActions(
                        close = { selection.onChange { emptySet() } },
                        selectAll = { selection.onChange { it.withAll(state.rows) } },
                        // Only on chats shown selected: none while a search's results are on their way.
                        pin = { if (rows.isNotEmpty()) selection.onPin(rows) },
                        export = { if (rows.isNotEmpty()) selection.onExport(rows) },
                        delete = { if (rows.isNotEmpty()) selection.onDelete(rows) },
                    ),
                )
                return@LocusScreen
            }
            LocusTopBar(
                stringResource(R.string.chat_home_chats_title),
                onBack = onBack,
                // While a search runs there's no count to give yet.
                status = {
                    if (state.searchPending) {
                        SupportingText(stringResource(R.string.chat_home_searching))
                    } else {
                        SupportingText(pluralStringResource(R.plurals.chat_home_chats, state.rows.size, state.rows.size))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, top = padding.calculateTopPadding() + Spacing.xs, bottom = padding.calculateBottomPadding() + Spacing.xxl),
        ) {
            item(key = "search") {
                SearchField(query, onQueryChange = { onSearch(it) }, placeholder = stringResource(R.string.chat_home_search), requestFocus = focusSearch)
            }
            if (projects.isNotEmpty()) {
                item(key = "project-filter") {
                    androidx.compose.foundation.lazy.LazyRow(Modifier.padding(top = Spacing.sm), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        item(key = "all") { LocusChip(stringResource(R.string.chat_home_all), variant = ChipVariant.Filter, selected = filter == null, onClick = { filter = null }) }
                        items(projects.size, key = { projects[it].id }) { i ->
                            val p = projects[i]
                            LocusChip(p.name, variant = ChipVariant.Filter, icon = LocusIcons.Folder, selected = filter == p.id, onClick = { filter = p.id })
                        }
                        item(key = "none") { LocusChip(stringResource(R.string.chat_home_no_project), variant = ChipVariant.Filter, selected = filter == NO_PROJECT, onClick = { filter = NO_PROJECT }) }
                    }
                }
            }
            if (searching && state.searchPending && state.rows.isEmpty()) {
                item(key = "searching") {
                    Row(Modifier.fillMaxWidth().padding(top = Spacing.xl), horizontalArrangement = Arrangement.Center) {
                        InlineSpinner(contentDescription = stringResource(R.string.chat_home_searching_description))
                    }
                }
            }
            if (searching && !state.searchPending && state.rows.isEmpty()) {
                item(key = "none") {
                    EmptyState(
                        stringResource(R.string.chat_home_no_matches),
                        stringResource(if (titlesOnly) R.string.chat_home_no_titles else R.string.chat_home_no_mentions, query.trim()),
                        Modifier.fillParentMaxHeight(0.6f),
                        icon = LocusIcons.Search,
                    ) {
                        OutlinedButton(onClick = { onSearch("") }) { Text(stringResource(R.string.chat_home_clear_search)) }
                    }
                }
            }
            if (searching && state.rows.isNotEmpty()) {
                item(key = "results-label") { SectionLabel(stringResource(if (titlesOnly) R.string.chat_home_titles_only else R.string.chat_home_newest_first)) }
                state.rows.forEachIndexed { i, row ->
                    item(key = "hit-${row.conversation.id}") {
                        Box(Modifier.cardSegment(i, state.rows.size)) {
                            Column {
                                if (i > 0) GroupDivider(inset = Insets.iconRow)
                                ConversationRowItem(row, actions, showMenuButton = true, hit = state.hits[row.conversation.id], selection = rowSelection(row))
                            }
                        }
                    }
                }
            }
            sections.forEach { (label, rows) ->
                item(key = "label-$label") { SectionLabel(label.asString()) }
                rows.forEachIndexed { i, row ->
                    item(key = "$label-${row.conversation.id}") {
                        Box(Modifier.cardSegment(i, rows.size)) {
                            Column {
                                if (i > 0) GroupDivider(inset = Insets.iconRow)
                                ConversationRowItem(row, actions, showMenuButton = true, selection = rowSelection(row))
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun chatSections(
    rows: List<ConversationRow>,
    includePinned: Boolean,
    now: Long = System.currentTimeMillis(),
    locale: Locale = Locale.getDefault(),
    zone: ZoneId = ZoneId.systemDefault(),
): List<Pair<UiText, List<ConversationRow>>> {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    // Older chats go under their month: "November", "November 2025" ("2025年11月" in Chinese).
    fun month(millis: Long, withYear: Boolean) =
        formatDateTime(millis, if (withYear) DateSkeleton.MONTH_YEAR else DateSkeleton.MONTH, locale, zone)
    fun label(millis: Long): UiText {
        val day: LocalDate = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
        val ago = today.toEpochDay() - day.toEpochDay()
        return when {
            ago <= 0 -> UiText.Res(R.string.chat_home_today)
            ago == 1L -> UiText.Res(R.string.chat_home_yesterday)
            ago < 7 -> UiText.Res(R.string.chat_home_previous_7)
            ago < 30 -> UiText.Res(R.string.chat_home_previous_30)
            day.year == today.year -> UiText.Plain(month(millis, withYear = false))
            else -> UiText.Plain(month(millis, withYear = true))
        }
    }
    val pinned = if (includePinned) rows.filter { it.conversation.pinned } else emptyList()
    val rest = (if (includePinned) rows.filterNot { it.conversation.pinned } else rows).sortedByDescending { it.conversation.updatedAt }
    // groupBy keeps first-seen order, which is newest first here.
    return listOfNotNull(pinned.takeIf { it.isNotEmpty() }?.let { UiText.Res(R.string.chat_home_pinned) to it }) +
        rest.groupBy { label(it.conversation.updatedAt) }.toList()
}

/**
 * The primary action, always in reach: the same composer as a chat, so the model, thinking, tools
 * and plan mode can be chosen before the chat exists; they apply to the chat the message starts.
 */
@Composable
private fun AskBar(
    composer: HomeComposer,
    actions: ComposerActions,
    onStart: (String) -> Unit,
    focusKey: Int = 0,
    listenKey: Int = 0,
    prompts: ComposerPrompts? = null,
    mentions: ComposerMentions? = null,
    /** No model provider: a message can only start a coding agent's chat, so Send without one picked opens the agents. */
    agentOnly: Boolean = false,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var sheet by rememberSaveable { mutableStateOf<ControlSheet?>(null) }
    val needsPick = agentOnly && composer.settings.agents?.chosen == null
    // In a dock, as in a chat: the list scrolls under a solid band that fades out above the composer,
    // so a row never shows half-hidden around it.
    FloatingLayer { BottomDock { LocusComposer(
        text = text,
        onTextChange = { text = it },
        settings = composer.settings,
        actions = actions,
        sheet = sheet,
        onSheet = { sheet = it },
        // The text stays while the user picks; the pick doesn't send it.
        onSend = { if (needsPick) sheet = ControlSheet.Agents else { onStart(text); text = "" } },
        attachments = composer.attachments,
        placeholder = stringResource(
            when {
                needsPick -> R.string.chat_home_ask_agent
                composer.settings.controls.temporary -> R.string.chat_home_ask_temporary
                else -> R.string.chat_home_ask
            },
        ),
        imeSend = true,
        focusKey = focusKey,
        listenKey = listenKey,
        prompts = prompts,
        mentions = mentions,
    ) } }
}

/**
 * The next step Quick start skipped (docs/design/onboarding-quick-start.md): what it gives the agent, one
 * button to the screen where it's done, and a close button. Set up or dismissed, the next one takes its place.
 */
@Composable
private fun HomeSetupCard(item: SetupItem, left: Int, actions: HomeActions, modifier: Modifier = Modifier) {
    val (copy, icon) = when (item) {
        SetupItem.Identity -> Triple(stringResource(R.string.chat_home_setup_identity_title), stringResource(R.string.chat_home_setup_identity_body), stringResource(R.string.chat_home_setup_identity_action)) to LocusIcons.Note
        SetupItem.Linux -> Triple(stringResource(R.string.chat_home_setup_linux_title), stringResource(R.string.chat_home_setup_linux_body), stringResource(R.string.chat_home_setup_linux_action)) to LocusIcons.Terminal
        SetupItem.Ssh -> Triple(stringResource(R.string.chat_home_setup_ssh_title), stringResource(R.string.chat_home_setup_ssh_body), stringResource(R.string.chat_home_setup_ssh_action)) to LocusIcons.Server
        SetupItem.Connectors -> Triple(stringResource(R.string.chat_home_setup_connectors_title), stringResource(R.string.chat_home_setup_connectors_body), stringResource(R.string.chat_home_setup_connectors_action)) to LocusIcons.Plug
    }
    SetupCard(
        title = copy.first,
        body = copy.second,
        icon = icon,
        action = copy.third,
        onAction = { actions.onOpenSetup(item) },
        onDismiss = { actions.onDismissSetup(item) },
        modifier = modifier,
        // No-break spaces keep "· 3 left" whole: at a large font it wraps after "setting", not before the count.
        eyebrow = stringResource(R.string.chat_home_setup_eyebrow, left),
    )
}

/** The latest answer from a scheduled task, so its news is on home rather than only in a notification. */
@Composable
private fun TaskResultCard(result: TaskResult, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    LocusCard(modifier, onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(LocusIcons.Clock, size = IconSize.large, tint = MaterialTheme.colorScheme.primary)
            // The time goes under the title when beside it would cut the title short (a large font).
            SideOrBelow(
                Modifier.weight(1f).padding(start = Spacing.sm),
                main = { Text(result.title, style = LocusType.cardTitle.directedBy(result.title), maxLines = 2, overflow = TextOverflow.Ellipsis) },
            ) { SupportingText(relativeTime(result.at)) }
        }
        SupportingText(
            result.summary.lineSequence().filter { it.isNotBlank() }.joinToString(" ").replace(Regex("[*_#`]"), ""),
            Modifier.padding(top = Spacing.sm),
            style = LocusType.rowSupporting,
            maxLines = 3,
        )
    }
}

/**
 * Projects on home: a shelf of small cards, one row high however many there are, the ones that need
 * the user first and then the most recently active ([homeProjects]). Each card says how many chats and
 * when, or that a chat in it is working or waiting for an approval. New comes first, so it's in reach
 * past any number of cards; All opens the full list. With none yet, a single row says what a project
 * is (docs/design/projects.md, "On home").
 */
@Composable
private fun ProjectsStrip(projects: List<HomeProject>, actions: HomeActions, modifier: Modifier = Modifier) {
    Column(modifier) {
        if (projects.isEmpty()) {
            CardGroup(Modifier.padding(top = Spacing.md)) {
                ListRow(
                    title = stringResource(R.string.chat_home_projects),
                    subtitle = stringResource(R.string.chat_home_projects_hint),
                    subtitleMaxLines = 2,
                    onClick = actions.onNewProject,
                    leading = { IconTile(LocusIcons.Folder) },
                    trailing = { Icon(LocusIcons.Add, contentDescription = stringResource(R.string.chat_projects_new), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                )
            }
            return@Column
        }
        SectionLabel(stringResource(R.string.chat_home_projects), action = stringResource(R.string.chat_home_all), onAction = actions.onOpenProjects)
        // Runs to the screen's edges, so a card scrolls off the screen rather than being cut at the margin.
        Shelf(bleed = Spacing.lg) {
            ShelfAddCard(stringResource(R.string.chat_home_new), contentDescription = stringResource(R.string.chat_projects_new), onClick = actions.onNewProject)
            projects.take(HOME_PROJECTS).forEach { p ->
                val line = projectLine(p)
                ShelfCard(
                    p.project.name,
                    onClick = { actions.onOpenProject(p.project.id) },
                    meta = line.meta,
                    status = line.status,
                    statusTone = line.tone,
                    contentDescription = line.spoken,
                )
            }
        }
    }
}

/** A project card's second line, and all of it as TalkBack reads it. */
private class ProjectLine(val meta: String, val status: String?, val tone: Tone, val spoken: String)

@Composable
private fun projectLine(p: HomeProject): ProjectLine {
    val chats = if (p.chats == 0) stringResource(R.string.chat_home_project_no_chats) else pluralStringResource(R.plurals.chat_home_chats, p.chats, p.chats)
    val (status, tone) = when {
        p.approvals == 1 -> stringResource(R.string.chat_home_project_needs_approval) to Tone.Caution
        p.approvals > 1 -> pluralStringResource(R.plurals.chat_home_project_n_need_approval, p.approvals, p.approvals) to Tone.Caution
        p.running == 1 -> stringResource(R.string.chat_home_working_status) to Tone.Live
        p.running > 1 -> pluralStringResource(R.plurals.chat_home_project_n_working, p.running, p.running) to Tone.Live
        else -> null to Tone.Neutral
    }
    val meta = if (p.chats == 0) chats else "$chats · ${shortRelativeTime(p.lastActive)}"
    val spoken = listOfNotNull(
        stringResource(R.string.chat_home_project_spoken, p.project.name),
        chats,
        if (p.chats > 0) stringResource(R.string.chat_home_project_last_active, relativeTime(p.lastActive)) else null,
        when {
            p.approvals > 0 -> pluralStringResource(R.plurals.chat_home_project_spoken_approvals, p.approvals, p.approvals)
            p.running > 0 -> pluralStringResource(R.plurals.chat_home_project_spoken_working, p.running, p.running)
            else -> null
        },
    ).joinToString(", ")
    return ProjectLine(meta, status, tone, spoken)
}
