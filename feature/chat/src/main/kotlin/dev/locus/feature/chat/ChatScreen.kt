package dev.locus.feature.chat

import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.StateHeader
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.model.Verification
import androidx.compose.ui.text.font.FontWeight
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.ui.text.style.TextDirection
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetPages
import dev.locus.core.designsystem.SheetWhen
import dev.locus.feature.chat.voice.MicTurn
import dev.locus.core.designsystem.shownChatTitle
import dev.locus.core.designsystem.joinSentences
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.ui.asString
import dev.locus.core.data.agent.HalfReply
import dev.locus.core.data.repository.addedToDraft
import dev.locus.core.ui.QuestionCard
import dev.locus.core.ui.UsageAction
import dev.locus.core.ui.UsageTarget
import dev.locus.core.ui.pressedOnceStill
import dev.locus.core.ui.rememberOpenUsage
import dev.locus.core.ui.rememberStillCard
import dev.locus.core.ui.standsStill
import dev.locus.core.ui.largeFont
import androidx.compose.runtime.getValue
import dev.locus.core.designsystem.SuggestionRow
import dev.locus.core.designsystem.Motion
import dev.locus.core.designsystem.LocusFeedbackState
import dev.locus.core.designsystem.rememberLocusFeedbackState
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.draw.rotate
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.wrapContentHeight
import android.content.res.Resources
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.ChatSizes
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.CompactIconButton
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.codeSpans
import dev.locus.core.designsystem.UserBubbleShape
import dev.locus.core.designsystem.inTranscript
import kotlinx.coroutines.delay
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.browser.HandOver
import dev.locus.core.designsystem.rememberLocalNetworkGate
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CodeTextStyle
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.TerminalColors
import dev.locus.core.designsystem.rememberCopyFeedback
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.accentFor
import dev.locus.core.designsystem.color
import dev.locus.core.designsystem.entrance
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.Part
import dev.locus.core.designsystem.localizedToolLabel
import dev.locus.core.designsystem.toolActivityText
import dev.locus.core.designsystem.ContextRing
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SettingsActionFor
import dev.locus.core.designsystem.hasSettingsAction
import dev.locus.core.designsystem.levelColor
import dev.locus.feature.chat.voice.hiddenUnderVoice
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Composable
fun ChatRoute(
    conversationId: String,
    onBack: () -> Unit,
    onOpenBrowser: () -> Unit,
    /** Opens the interactive terminal (the terminal panel's "Open terminal"). */
    onOpenTerminal: () -> Unit = {},
    draft: String? = null,
    /** Opens another chat (a fork of this one), optionally with a draft in its composer. */
    onOpenChat: (id: String, draft: String?) -> Unit = { _, _ -> },
    /** Opens the chat this one's draft was moved to: back to it when it's open further down (docs/design/move-draft.md). */
    onOpenMovedDraft: (String) -> Unit = { onOpenChat(it, null) },
    /** Open at this message (a search result), switching to its branch when it isn't shown. */
    focusMessageId: String? = null,
    /** Goes up each time this open chat is asked for [focusMessageId], so the same message is shown again. */
    focusAsk: Int = 0,
    /** Opens Activity narrowed to one task's entries (from a task receipt). */
    onOpenActivity: (dev.locus.core.model.TaskActivityFilter) -> Unit = {},
    /** Opens a project's page (from the project chip under the title). */
    onOpenProject: (String) -> Unit = {},
    /** Opens a project's editor (a failure banner's "Project settings", for its backup models). */
    onEditProject: (String) -> Unit = onOpenProject,
    /** Open voice mode on arrival (the Voice launcher shortcut). */
    startVoice: Boolean = false,
    /** Opens a workspace file in Locus's viewer (a sent file's Open); null sends Open to another app. */
    onOpenWorkspaceFile: ((String) -> Unit)? = null,
    /** Opens the workspace's trash, where Restore is (the sync conflict banner's Open trash). */
    onOpenWorkspaceTrash: () -> Unit = {},
    /**
     * Opens Library → Memory at what a "Noted" row saved (docs/design/learning.md): [MemoryLink.PROFILE] for About you,
     * else a note's key (the project's id, empty for general memory, then "/" and the topic).
     */
    onOpenMemory: (String) -> Unit = {},
    /**
     * Opens Tasks, where a new task's sheet opens on what "Repeat as a task" or a task_draft card's Review left for it
     * (docs/design/scheduled-runs.md, "From a chat"). Null: neither is offered.
     */
    onOpenTasks: (() -> Unit)? = null,
    /** Coding agents' links from the model sheet (docs/design/unified-agent-chats.md): the Agents screen, Linux, the terminal. */
    agentLinks: AgentPickActions = AgentPickActions(),
    /** Opens a reply's source in Locus's own browser (docs/design/web-sources.md); null: the system's link handler. */
    onOpenWebPage: ((String) -> Unit)? = null,
    /** Report a reply and Hide this reply (docs/design/report-reply.md). */
    replyReports: ReplyReportViewModel = hiltViewModel(key = "reports:$conversationId"),
) {
    val viewModel = hiltViewModel<ChatViewModel, ChatViewModel.Factory>(key = conversationId) { it.create(conversationId) }
    // Each chat has its own browser; the full-screen browser opened from here shows this chat's.
    LaunchedEffect(viewModel) { viewModel.focusBrowser() }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // As on Home: a start that opens in this chat shows it with its messages.
    ReportDrawnWhen { !state.loading }
    SaveLoginOffer(viewModel.browser)
    val project by viewModel.projectInfo.collectAsStateWithLifecycle()
    val projectNotice by viewModel.projectNotice.collectAsStateWithLifecycle()
    var projectSheet by remember { mutableStateOf(false) }
    val remote by viewModel.remoteInfo.collectAsStateWithLifecycle()
    var remoteSheet by remember { mutableStateOf(false) }
    val empty = !state.loading && state.items.isEmpty()
    val projectHeader = projectHeader(state, project, remote, onProject = { projectSheet = true }, onRemote = { remoteSheet = true })
    SheetFor(remote?.takeIf { remoteSheet }) { info ->
        ChatRemoteSheet(info, onDismiss = { remoteSheet = false }, onOpenProject = { onOpenProject(info.projectId) })
    }
    SheetFor((project to empty).takeIf { projectSheet }) { (project, empty) ->
        ChatProjectSheet(
            project, empty,
            onDismiss = { projectSheet = false },
            onOpenProject = onOpenProject,
            onMove = viewModel::moveToProject,
            onContinueIn = { id -> viewModel.continueInProject(id) { chat, text -> onOpenChat(chat, text) } },
        )
    }
    val workflows = rememberChatWorkflows(conversationId, project.current, hiltViewModel<ChatWorkflowsViewModel>(key = "workflows-$conversationId"))
    val backups = rememberChatBackups(conversationId, project.current?.id, onEditProject)
    val prompts = rememberComposerPrompts(hiltViewModel<ComposerPromptsViewModel>(key = "prompts-$conversationId"))
    val mentions = rememberChatMentions(conversationId, project.current)
    SheetFor(projectNotice) { note ->
        dev.locus.core.designsystem.LocusSheet(title = stringResource(R.string.chat_screen_not_moved), subtitle = note.asString(), onDismiss = viewModel::dismissProjectNotice) {}
    }
    // Read only inside the live bubble (through the lambda), so deltas don't recompose this screen.
    val streaming = viewModel.streamingText.collectAsStateWithLifecycle()
    val streamingText = remember(streaming) { { streaming.value } }
    val reasoning = viewModel.reasoningText.collectAsStateWithLifecycle()
    val reasoningText = remember(reasoning) { { reasoning.value } }
    val sent by viewModel.sent.collectAsStateWithLifecycle()
    val aside by viewModel.aside.collectAsStateWithLifecycle()
    val sendWarning by viewModel.sendWarning.collectAsStateWithLifecycle()
    val heatHold by viewModel.heatHold.collectAsStateWithLifecycle()
    val compareConfirm by viewModel.compareConfirm.collectAsStateWithLifecycle()
    val planRunConfirm by viewModel.planRunConfirm.collectAsStateWithLifecycle()
    val heatServices by viewModel.heatServices.collectAsStateWithLifecycle()
    val modelSilent by viewModel.modelSilent.collectAsStateWithLifecycle()
    val syncConflict by viewModel.syncConflict.collectAsStateWithLifecycle()
    val retirementNotice by viewModel.retirementNotice.collectAsStateWithLifecycle()
    val retirement = retirementDock(retirementNotice, viewModel)
    // Android 17 blocks LAN providers (Ollama, LM Studio…) until the user allows local network access.
    val localNetwork = rememberLocalNetworkGate()
    val send = remember(viewModel, localNetwork) {
        { text: String -> localNetwork.run(viewModel.uiState.value.provider?.baseUrl.orEmpty()) { viewModel.send(text) } }
    }
    val sendSpoken = rememberSendSpoken(viewModel, localNetwork)
    val artifactContext = androidx.compose.ui.platform.LocalContext.current
    // The chat screen's message host, made here so what the route sets up reports through it too.
    val feedbackState = rememberLocusFeedbackState()
    // Publish to your own host (docs/design/publish.md): an artifact from its card, the chat from Share chat.
    val publishing: PublishViewModel = hiltViewModel(key = "publish-$conversationId")
    val pageLabels = rememberPageLabels()
    // What an artifact card can do here: save its source into the workspace, share a picture of it, publish it.
    val artifactHost = remember(viewModel, feedbackState, publishing, pageLabels) {
        dev.locus.core.markdown.artifact.ArtifactHost(
            saveToWorkspace = viewModel::saveArtifact,
            shareImage = { artifact, name, png ->
                shareArtifactImage(artifactContext, name, png, feedbackState, conversationId, ai = replyOf(artifact, viewModel.uiState.value.items) != null)
            },
            publish = { artifact -> publishing.open(PublishSource.Page(conversationId, artifact, replyOf(artifact, viewModel.uiState.value.items)), pageLabels) },
        )
    }
    // Voice mode (docs/design/voice-mode.md): over the chat, talking to this chat's agent.
    val voiceContext = androidx.compose.ui.platform.LocalContext.current
    val canVoice = remember { android.speech.SpeechRecognizer.isRecognitionAvailable(voiceContext) }
    var voiceOpen by rememberSaveable { mutableStateOf(false) }
    var voiceStarted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(startVoice, canVoice) {
        if (startVoice && !voiceStarted) {
            voiceStarted = true
            voiceOpen = canVoice
        }
    }
    // Voice mode would cover the message.
    OnFocusAsked(focusAsk) { voiceOpen = false }
    // The steps card's "Memory read" list: Forget a topic in place, and show ones no longer saved.
    val forgottenMemory by viewModel.forgottenMemory.collectAsStateWithLifecycle()
    val memoryReads = remember(viewModel, forgottenMemory) {
        MemoryReadActions(forgotten = forgottenMemory, forget = viewModel::forgetMemoryRead, check = viewModel::checkMemoryReads)
    }
    // The "Noted" row under a reply: Undo in place, Edit in Library (docs/design/learning.md).
    val notedStatus by viewModel.notedStatus.collectAsStateWithLifecycle()
    val noted = remember(viewModel, notedStatus, onOpenMemory) {
        NotedActions(status = notedStatus, undo = viewModel::undoNoted, edit = { viewModel.openNoted(it, onOpenMemory) }, check = viewModel::checkNoted)
    }
    val providerDrafts by viewModel.providerDrafts.collectAsStateWithLifecycle()
    // task_draft cards and "Repeat as a task" (docs/design/scheduled-runs.md, "From a chat").
    val taskDraftMarks by viewModel.taskDraftMarks.collectAsStateWithLifecycle()
    val taskDraftTaskIds by viewModel.taskDraftTaskIds.collectAsStateWithLifecycle()
    // Only in a chat that can open Tasks, and never in an imported archive: its cards and messages are read-only there.
    val archived = state.importedFrom != null
    val taskDrafts = remember(viewModel, taskDraftMarks, taskDraftTaskIds, onOpenTasks, conversationId, archived) {
        taskDraftActions(conversationId, taskDraftMarks, taskDraftTaskIds, viewModel::dismissTaskDraft, onOpenTasks.takeUnless { archived })
    }
    val followUpPlans by viewModel.followUpPlans.collectAsStateWithLifecycle()
    val followUps = remember(viewModel, followUpPlans, archived) { FollowUpActions(followUpPlans, viewModel::cancelFollowUp.takeUnless { archived }) }
    // Coding agents in the model sheet and `/` words (docs/design/unified-agent-chats.md, "Picking an agent").
    val agentPicker by viewModel.agentPicker.collectAsStateWithLifecycle()
    AgentNotice(viewModel, feedbackState)
    UndoProblems(viewModel.undoProblems, feedbackState)
    val agentActions = remember(viewModel, agentLinks) {
        { draft: () -> String, clear: () -> Unit -> viewModel.agentActions(onOpenChat, draft, clear, agentLinks) }
    }
    // "Move draft to…" in the + sheet (docs/design/move-draft.md): the chat it went to opens, with the draft in its box.
    val moveDraft = remember(viewModel) { { draft: () -> String -> viewModel.draftMoveActions(draft) } }
    val draftEvent by viewModel.draftEvent.collectAsStateWithLifecycle()
    val rewindPreview by viewModel.rewindPreview.collectAsStateWithLifecycle()
    val hiddenReplies by replyReports.hidden.collectAsStateWithLifecycle()
    val reportSheet by replyReports.sheet.collectAsStateWithLifecycle()
    val reporting = remember(replyReports, hiddenReplies, conversationId) { replyReports.reporting(conversationId, hiddenReplies) }
    // Lock this chat from its menu, where the phone has a screen lock to ask with (docs/design/app-lock.md).
    val chatLock: ChatLockViewModel = hiltViewModel()
    val lock = rememberChatLockItem(conversationId, chatLock)
    // Other chats waiting for the user: a banner under the title that opens the one waiting longest.
    val waitingChats: WaitingChatsViewModel = hiltViewModel()
    val waitingEntries by waitingChats.entries.collectAsStateWithLifecycle()
    val waiting = remember(waitingEntries, conversationId) { waitingBanner(waitingEntries, exclude = setOf(conversationId)) }
    // A reply's sources open in Locus's own browser (docs/design/web-sources.md), through the same link check as its links.
    val withWebPages = remember(state, onOpenWebPage) { state.withWebPages(onOpenWebPage) }
    val publishChat = remember(publishing, pageLabels) {
        {
            val chat = state
            val date = chat.createdAt.takeIf { it > 0 }?.let { java.text.DateFormat.getDateInstance(java.text.DateFormat.LONG).format(java.util.Date(it)) }
            publishing.open(PublishSource.Chat(conversationId, chat.title, date, chat.items), pageLabels)
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalChatPublish provides publishChat,
        dev.locus.core.markdown.artifact.LocalArtifactHost provides artifactHost,
        LocalMemoryReads provides memoryReads,
        LocalProviderDrafts provides providerDrafts,
        LocalTaskDrafts provides taskDrafts,
        LocalFollowUps provides followUps,
        LocalOpenWorkspaceFile provides onOpenWorkspaceFile,
        LocalLeaveOut provides rememberLeaveOut(conversationId, state),
        LocalBrowserPages provides viewModel::pageAt,
    ) { // (body not re-indented, to keep the diff small)
    ReplyReportHost(reporting, reportSheet, replyReports.actions) {
    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
    // "Continue in Locus" on an imported archive: a new chat whose first message (a draft the user sends) names this one.
    val continueDraft = state.importedFrom?.let { stringResource(R.string.chat_imported_continue_draft, state.title, it.displayName, conversationId) }
    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().hiddenUnderVoice(voiceOpen)) {
    LeftoversHost()
    ChatScreen(
        waiting = waiting,
        onOpenWaiting = { id -> onOpenChat(id, null) },
        lock = lock,
        mute = rememberChatMuteItem(conversationId),
        leftovers = rememberLeftoversItem(conversationId),
        onContinueImported = { viewModel.continueImported { id -> onOpenChat(id, continueDraft) } },
        onVoiceMode = if (canVoice) ({ voiceOpen = true }) else null,
        state = withWebPages,
        sent = sent,
        onShowSent = remember(viewModel) { viewModel::showSent },
        sentKept = remember(viewModel) { viewModel::sentKept },
        noted = noted,
        onHideSent = viewModel::hideSent,
        contextBreakdown = remember(viewModel) { viewModel::contextBreakdown },
        streamingText = streamingText,
        onBack = onBack,
        onOpenBrowser = onOpenBrowser,
        onOpenTerminal = onOpenTerminal,
        onSend = send,
        onStop = viewModel::stop,
        chatId = conversationId,
        onAnswer = viewModel::answer,
        onRemember = viewModel::answerRemembering,
        onDenyWithReason = viewModel::denyWithReason,
        onAnswerQuestion = viewModel::answerQuestion,
        onDismissMessages = viewModel::dismissMessages,
        onResume = viewModel::resume,
        onAttach = viewModel::attach,
        onRemoveAttachment = viewModel::removeAttachment,
        onRemovePick = viewModel::removePick,
        onCompact = viewModel::compactNow,
        onSaveExport = viewModel::saveExport,
        projectHeader = projectHeader,
        feedbackState = feedbackState,
        reasoningText = reasoningText,
        // Remembered like the bundles below: the transcript's rows get them, and a new instance per state emission
        // would recompose every row on screen (docs/design/transcript-reads.md).
        controls = remember(viewModel) { viewModel.controlActions() },
        branches = remember(viewModel, onOpenChat) { viewModel.branchActions(onOpenChat) },
        queue = remember(viewModel) {
            QueueActions(
                edit = viewModel::editQueued,
                cancel = viewModel::cancelQueued,
                discard = viewModel::discardQueued,
            )
        },
        browserView = { modifier -> ChatBrowserView(viewModel.browser, conversationId, modifier) },
        aside = aside,
        asideActions = remember(viewModel) { AsideActions(ask = viewModel::askAside, dismiss = viewModel::dismissAside, clear = viewModel::clearAside) },
        draft = draft,
        savedDraft = remember(viewModel) { viewModel.savedDraft },
        onDraftChange = viewModel::setDraft,
        focusMessageId = focusMessageId,
        focusAsk = focusAsk,
        onOpenActivity = onOpenActivity,
        sendWarning = sendWarning,
        heatHold = heatHold,
        compareConfirm = compareConfirm,
        planRunConfirm = planRunConfirm,
        heatServices = heatServices,
        modelSilent = modelSilent,
        retirement = retirement,
        heatActions = remember(viewModel) { viewModel.heatActions() },
        syncConflict = syncConflict,
        syncConflictActions = remember(viewModel, onOpenWorkspaceTrash) { SyncConflictActions(openTrash = onOpenWorkspaceTrash, dismiss = viewModel::dismissSyncConflict) },
        warningActions = remember(viewModel) {
            SendWarningActions(switchAndSend = viewModel::switchAndSend, sendAnyway = viewModel::sendAnyway, dismiss = viewModel::dismissSendWarning)
        },
        changes = remember(viewModel) { viewModel.changeActions() },
        workflows = workflows,
        rewindPreview = rewindPreview,
        history = remember(viewModel) { viewModel.historyActions() },
        prompts = prompts,
        mentions = mentions,
        inProject = mentions.inProject,
        agents = agentPicker,
        agentActions = agentActions,
        // Not on an imported archive: it takes no messages.
        moveDraft = moveDraft.takeIf { state.importedFrom == null },
        draftEvent = draftEvent,
        onDraftEvent = rememberDraftEvents(viewModel, onOpenMovedDraft),
        draftUndo = remember(viewModel) { viewModel.draftUndoActions() },
        quotes = viewModel.quotes.collectAsStateWithLifecycle().value,
        quoteActions = remember(viewModel) { viewModel.quoteActions() },
        backups = backups,
    )
    }
    if (voiceOpen) {
        dev.locus.feature.chat.voice.VoiceMode(
            view = dev.locus.feature.chat.voice.voiceView(state, dev.locus.feature.chat.voice.rememberVoiceWords()),
            settings = state.voice,
            // Spoken, the quotes wait in the composer (docs/design/quote-reply.md).
            agent = dev.locus.feature.chat.voice.chatVoiceAgent(sendSpoken, viewModel::answer),
            blocked = voiceBlocked(sendWarning, heatHold),
            onExit = { voiceOpen = false },
        )
    }
    PublishSheetHost(publishing, chatLock, conversationId)
    }
    }
    }
}

/** The user signed in themselves in the live browser panel: offer to save it (docs/design/browser.md, "Saved logins"). */
@Composable
private fun SaveLoginOffer(browser: dev.locus.core.browser.AgentBrowser) {
    val loginOffer by browser.loginOffer.collectAsStateWithLifecycle()
    val loginScope = androidx.compose.runtime.rememberCoroutineScope()
    SheetFor(loginOffer) { offer ->
        dev.locus.core.ui.SaveLoginSheet(
            host = dev.locus.core.model.SiteOrigin.host(offer.origin),
            username = offer.username,
            isUpdate = offer.isUpdate,
            onSave = { user -> loginScope.launch { browser.saveOffer(user) } },
            onNever = { loginScope.launch { runCatching { browser.neverOfferSite() } } },
            onDismiss = browser::dismissOffer,
            saveFailed = offer.saveFailed,
        )
    }
}

/**
 * The chip under the title: the chat's project, or (when there are projects) a way to put a new chat in one.
 * A temporary chat is never in a project: ChatScreen shows its Temporary line there instead.
 */
private fun projectHeader(
    state: ChatUiState,
    project: ChatProjectInfo,
    remote: ChatRemoteInfo?,
    onProject: () -> Unit,
    onRemote: () -> Unit,
): (@Composable () -> Unit)? {
    val empty = !state.loading && state.items.isEmpty()
    val current = project.current
    return when {
        state.controls.temporary -> null
        current != null -> {
            {
                // A project linked to an SSH machine says so next to its name: "Running on build-server".
                androidx.compose.foundation.layout.Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(dev.locus.core.designsystem.Spacing.md)) {
                    ProjectChip(current.name, onClick = onProject)
                    remote?.let { RemoteChip(it, onClick = onRemote) }
                }
            }
        }
        project.all.isNotEmpty() -> { { ProjectChip(stringResource(if (empty) R.string.chat_screen_add_to_project else R.string.chat_screen_no_project), onClick = onProject) } }
        else -> null
    }
}

/** The live browser panel's page: this chat's browser in a WebView, detached on close so it keeps working off screen. */
@Composable
private fun ChatBrowserView(browser: dev.locus.core.browser.AgentBrowser, conversationId: String, modifier: Modifier = Modifier) {
    val activity = androidx.compose.ui.platform.LocalContext.current.findActivity()
    if (activity != null) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { dev.locus.core.browser.WebViewHost(activity, browser, conversationId) },
            modifier = modifier,
            // Detach on close so the browser keeps working off screen.
            onRelease = { host -> host.release() },
        )
    }
}

/** Why voice mode can't send just now: the model can't take the message, or the phone is too hot. */
@Composable
private fun voiceBlocked(sendWarning: SendWarning?, heatHold: HeatHold?): String? = when {
    sendWarning != null -> stringResource(R.string.chat_voice_say_blocked_model)
    heatHold != null -> stringResource(R.string.chat_voice_say_blocked_heat)
    else -> null
}

private fun ChatViewModel.controlActions() = ChatControlActions(
    setModel = ::setModel,
    prepareModels = ::prepareModels,
    toggleFavorite = { toggleFavorite(it) },
    changeModels = { id, change -> changePickerModels(id, change) },
    reloadModels = ::reloadModels,
    setDefaultProvider = { setDefaultProvider(it) },
    setEffort = { setEffort(it) },
    setPlanMode = { setPlanMode(it) },
    setToolEnabled = { key, on -> setToolEnabled(key, on) },
    setBudget = { setBudget(it) },
    answerBudget = { answerBudget(it) },
    setMode = { setMode(it) },
    setAuto = { setAuto(it) },
    approvePlan = ::approvePlan,
    cancelPlan = { cancelPlan() },
    runAnyway = ::runAnyway,
    dismissReviewerBlock = ::dismissReviewerBlock,
    dismissParked = ::dismissParked,
    setCompare = ::setCompare,
    keepAnswer = ::keepAnswer,
    confirmCompare = ::confirmCompare,
    dismissCompare = ::dismissCompareConfirm,
    setPlanRun = ::setPlanRun,
    confirmPlanRun = ::confirmPlanRun,
    dismissPlanRun = ::dismissPlanRunConfirm,
)

private fun ChatViewModel.branchActions(onOpenChat: (id: String, draft: String?) -> Unit) = BranchActions(
    regenerate = { regenerate(it) },
    edit = ::edit,
    switchTo = { switchBranch(it) },
    fork = { id, user -> fork(id, user, onOpenChat) },
)

private fun ChatViewModel.heatActions() = HeatActions(
    light = ::sendLight, sendAnyway = ::sendDespiteHeat, dismiss = ::dismissHeatHold,
    runDeferred = ::runDeferredNow,
    stopServices = { stopServicesForHeat() }, dismissServices = { dismissHeatServices() },
    keepGoing = ::keepGoingScreenOff,
)

private fun ChatViewModel.changeActions() = ChangeActions(
    check = ::checkUndo,
    checkTurn = ::checkUndoTurn,
    undo = { ids -> undo(ids = ids) },
    undoTurn = { turn -> undo(turnId = turn) },
)

private fun ChatViewModel.historyActions() = HistoryActions(
    prepareRewind = ::prepareRewind,
    confirmRewind = ::confirmRewind,
    dismissRewind = ::dismissRewind,
    summariseFrom = ::summariseFrom,
    useSummary = ::useSummary,
    discardSummary = ::discardSummary,
    editSummary = ::editSummary,
)

/**
 * The publish sheet while one is open. Publishing from a locked chat asks for authentication right
 * before the upload, every time ([PublishPolicy]).
 */
@Composable
private fun PublishSheetHost(publishing: PublishViewModel, chatLock: ChatLockViewModel, conversationId: String) {
    val lockStatus by chatLock.status.collectAsStateWithLifecycle()
    val ui by publishing.ui.collectAsStateWithLifecycle()
    SheetFor(ui.takeIf { it.open }) { shown ->
        val pages by publishing.pages.collectAsStateWithLifecycle()
        val unlock = dev.locus.core.ui.rememberUnlock(chatLock.appLock, stringResource(R.string.chat_publish_unlock_prompt)) { publishing.publish() }
        val actions = remember(publishing, unlock, lockStatus, conversationId) {
            PublishActions(
                selectHost = publishing::selectHost,
                setIncludeToolResults = publishing::setIncludeToolResults,
                setUpdate = publishing::setUpdate,
                build = publishing::build,
                toConfirm = publishing::toConfirm,
                back = publishing::back,
                publish = { if (PublishPolicy.needsUnlock(lockStatus, conversationId)) unlock.launcher.launch() else publishing.publish() },
                close = publishing::close,
                unpublish = publishing::unpublish,
                forget = publishing::forget,
            )
        }
        PublishSheet(shown, pages, actions)
    }
}

/** The published page's words, in the app's language. */
@Composable
private fun rememberPageLabels(): PageLabels {
    val resources = androidx.compose.ui.platform.LocalResources.current
    return remember(resources) {
        PageLabels(
            you = resources.getString(R.string.chat_publish_page_you),
            locus = resources.getString(R.string.chat_publish_page_locus),
            subtitle = resources.getString(R.string.chat_publish_page_subtitle),
            noDate = resources.getString(R.string.chat_publish_page_no_date),
            summarised = resources.getString(R.string.chat_publish_page_summarised),
            nothingNew = resources.getString(R.string.chat_follow_up_no_news_note),
            ranAnyway = resources.getString(R.string.chat_export_ran_anyway),
            attached = resources.getString(R.string.chat_publish_page_attached),
            sent = resources.getString(R.string.chat_publish_page_sent),
            result = resources.getString(R.string.chat_publish_page_result),
            memoryHidden = resources.getString(R.string.chat_publish_page_memory),
            memoryStep = resources.getString(R.string.chat_publish_page_memory_step),
            plan = resources.getString(R.string.chat_publish_page_plan),
            changed = resources.getString(R.string.chat_publish_page_changed),
            ai = resources.getString(R.string.chat_publish_page_ai),
        )
    }
}

private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ChatScreen(
    state: ChatUiState,
    /** Under the title: the chat's project chip; null when there are no projects. */
    projectHeader: (@Composable () -> Unit)? = null,
    /** Lock or unlock this chat ([rememberChatLockItem]); null where the phone has no screen lock. */
    lock: ChatMenuItem? = null,
    /** Mute or unmute this chat's notifications ([rememberChatMuteItem]). */
    mute: ChatMenuItem? = null,
    /** What this chat left behind ([rememberLeftoversItem]). */
    leftovers: ChatMenuItem? = null,
    /** Where the chat's short messages show (above the composer); the route shares it with what it sets up. */
    feedbackState: LocusFeedbackState = rememberLocusFeedbackState(),
    onBack: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenTerminal: () -> Unit = {},
    /** The reply streaming in now; a lambda so only the live bubble reads (and recomposes on) it. */
    streamingText: () -> String = { state.run.streamingText },
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onAnswer: (String, Boolean) -> Unit,
    /** The chat shown, so its status line (#664) starts afresh for another; null where only one is ever shown. */
    chatId: String? = null,
    /** "Allow for this chat" or "Always allow …" on an approval card that offers them. */
    onRemember: (String, dev.locus.core.agent.ApprovalAnswer) -> Unit = { _, _ -> },
    /** Deny with the user's reason for the agent (the card's "Deny with a reason"). */
    onDenyWithReason: ((String, String) -> Unit)? = { _, _ -> },
    onAnswerQuestion: (String, dev.locus.core.agent.tools.QuestionAnswer) -> Unit = { _, _ -> },
    onDismissMessages: () -> Unit,
    onResume: () -> Unit,
    onAttach: (List<android.net.Uri>) -> kotlinx.coroutines.Deferred<Int> = { kotlinx.coroutines.CompletableDeferred(0) },
    onRemoveAttachment: (Part.Attachment) -> Unit = {},
    /** The composer's ✕ on the element picked in the browser for the next message. */
    onRemovePick: () -> Unit = {},
    onCompact: () -> Unit = {},
    browserView: (@Composable (Modifier) -> Unit)? = null,
    draft: String? = null,
    /** The text left unsent in this chat's composer last time (#319); [draft] goes first when there is one. */
    savedDraft: String = "",
    /** The composer's unsent text changed (not a message being edited), to keep it when the chat is left (#319). */
    onDraftChange: (String) -> Unit = {},
    /** The live reasoning; a lambda for the same reason as [streamingText]. */
    reasoningText: () -> String = { state.run.reasoning },
    controls: ChatControlActions = ChatControlActions(),
    branches: BranchActions = BranchActions(),
    queue: QueueActions = QueueActions(),
    /** The "What was sent" sheet; null when closed. */
    sent: SentState? = null,
    /** Opens it for a reply's request (its message id), or the chat's latest request when null. */
    onShowSent: (String?) -> Unit = {},
    /** Whether the request behind a reply (its message id) is still kept in memory, so the sheet can show it. */
    sentKept: (String) -> Boolean = { true },
    onHideSent: () -> Unit = {},
    /** What filled the context in the chat's latest request, for the context sheet; null when none is kept. */
    contextBreakdown: suspend () -> dev.locus.core.agent.ContextBreakdown? = { null },
    /** Copies a chat export into the workspace; returns its workspace path. */
    onSaveExport: suspend (name: String, file: java.io.File) -> String = { name, _ -> name },
    focusMessageId: String? = null,
    /** Goes up each time this open chat is asked for [focusMessageId], so the same message is shown again. */
    focusAsk: Int = 0,
    /** This chat's side questions (`/btw`); null before the first. */
    aside: dev.locus.core.data.agent.SideThread? = null,
    asideActions: AsideActions = AsideActions(),
    changes: ChangeActions = ChangeActions(),
    /** Opens Activity on a task's entries (a receipt's approval counts). */
    onOpenActivity: (dev.locus.core.model.TaskActivityFilter) -> Unit = {},
    /** The chat's model can't take the message just sent ([SendWarning]); null when there's nothing to warn about. */
    sendWarning: SendWarning? = null,
    warningActions: SendWarningActions = SendWarningActions(),
    /** A message held before an on-device reply while the phone is hot or in battery saver ([HeatHold]). */
    heatHold: HeatHold? = null,
    heatActions: HeatActions = HeatActions(),
    /** Linux services running while the phone is critically hot, to suggest stopping (never stopped on its own). */
    heatServices: List<String> = emptyList(),
    /** This chat's on-device model is loaded but has shown nothing for a long time (docs/design/ondevice-silence.md). */
    modelSilent: Boolean = false,
    /** Files of the chat's linked project that changed on both sides at a sync, until dismissed; null when none did. */
    syncConflict: ChatSyncConflict? = null,
    syncConflictActions: SyncConflictActions = SyncConflictActions(),
    /** The chat's model is near or past its retirement day (docs/design/model-retirements.md); null when it isn't. */
    retirement: RetirementDock? = null,
    /** Saving a task as a workflow and running one (docs/design/workflows.md). */
    workflows: WorkflowActions = WorkflowActions(),
    /** The "Noted" rows under replies that saved to memory (docs/design/learning.md). */
    noted: NotedActions = NotedActions(),
    /** Saved prompts in the composer (docs/design/saved-prompts.md); null where they aren't offered. */
    prompts: ComposerPrompts? = null,
    /** The composer's `@` list of the chat's files; null where it isn't offered. */
    mentions: ComposerMentions? = null,
    /** The chat belongs to a project: the composer offers `/review`, `/test` and `/init`. */
    inProject: Boolean = false,
    /** Opens voice mode over this chat (docs/design/voice-mode.md); null where there's no speech recognizer. */
    onVoiceMode: (() -> Unit)? = null,
    /** What Rewind here would do, while its confirm sheet is open (docs/design/rewind.md). */
    rewindPreview: dev.locus.core.data.agent.RewindPreview? = null,
    history: HistoryActions = HistoryActions(),
    /** Other chats waiting for the user ("2 chats are waiting for you"); null when none is. */
    waiting: WaitingBannerState? = null,
    /** Opens the chat that has waited longest, from that banner. */
    onOpenWaiting: (String) -> Unit = {},
    /** An imported archive's "Continue in Locus" (docs/design/import-chats.md). */
    onContinueImported: () -> Unit = {},
    /** A Compare send waiting for the user's OK on its estimate (docs/design/compare-models.md); null when none. */
    compareConfirm: CompareConfirm? = null,
    /** An approval on another model waiting for the user's OK (docs/design/plan-run.md); null when none. */
    planRunConfirm: PlanRunConfirm? = null,
    /** Coding agents the model sheet offers (docs/design/unified-agent-chats.md); null where they aren't. */
    agents: AgentPickerData? = null,
    /** What picking one does, given the box's text (kept as the draft) and a way to empty the box. */
    agentActions: ((draft: () -> String, clear: () -> Unit) -> AgentPickActions)? = null,
    /** "Move draft to…", given the box's text; null where it isn't offered. */
    moveDraft: ((draft: () -> String) -> DraftMoveActions)? = null,
    /** What the box has to do after a draft moved away or arrived; [onDraftEvent] once it's done. */
    draftEvent: DraftEvent? = null,
    onDraftEvent: (DraftEvent) -> Unit = {},
    /** Undo for a draft just moved here, as the chat's message (docs/design/move-draft.md). */
    draftUndo: DraftUndoActions? = null,
    /** The passages quoted for the next message (docs/design/quote-reply.md). */
    quotes: List<dev.locus.core.model.QuotedPassage> = emptyList(),
    /** Quoting from the replies and the composer's quote cards; null where nothing can be quoted. */
    quoteActions: QuoteActions? = null,
    /** The chat's backup models (docs/design/fallbacks.md, "Per project and chat"); null where it uses none. */
    backups: ChatBackups? = null,
) {
    val ui = ChatScreenState(
        // Opening at a search result: until it's been shown, keep the list where we put it.
        focusState = rememberSaveable { mutableStateOf(focusMessageId) },
        flashKeyState = remember { mutableStateOf<String?>(null) },
        panelState = rememberSaveable { mutableStateOf<LivePanelKind?>(null) },
        // Hoisted so the empty-state suggestions can fill the composer.
        // The chat's own unsent text first: [draft] is a new chat's.
        textState = rememberSaveable { mutableStateOf(savedDraft.ifBlank { draft.orEmpty() }) },
        sheetState = rememberSaveable { mutableStateOf<ControlSheet?>(null) },
        // What a temporary chat means, from the Temporary chip under the title.
        temporarySheetState = rememberSaveable { mutableStateOf(false) },
        // The composer's Aside switch: the next Send asks a side question (as `/btw`) instead of messaging the task.
        asideOnState = rememberSaveable { mutableStateOf(false) },
        // Plans the user cancelled here; Cancel also turns plan mode off, which is what persists.
        cancelledPlansState = rememberSaveable { mutableStateOf(listOf<String>()) },
        // The user message being edited: sending makes a branch beside it. Null sends a new message.
        editingState = rememberSaveable { mutableStateOf<String?>(null) },
        // The queued message being edited (steer and queue): sending changes it before it goes.
        editingQueuedState = rememberSaveable { mutableStateOf<String?>(null) },
        // What the composer held when an edit began: it comes back when the edit is sent or cancelled (#319).
        stashedState = rememberSaveable { mutableStateOf<String?>(null) },
        // Summarise from here: the message whose sheet is open.
        summariseFromState = rememberSaveable { mutableStateOf<String?>(null) },
        // A new summary draft opens its editor once; closing it leaves the draft as a card at the end of the chat.
        reviewedDraftState = rememberSaveable { mutableStateOf<String?>(null) },
        reviewingState = rememberSaveable { mutableStateOf(false) },
        // The checkpoint whose summary is being edited.
        editingSummaryState = rememberSaveable { mutableStateOf<String?>(null) },
        showTokensState = remember { mutableStateOf(false) },
        // The error banner's Details: what failed, with the provider's scrubbed answer.
        showFailureState = remember { mutableStateOf(false) },
        // A search result on another branch: switch to it once.
        askedBranchState = rememberSaveable { mutableStateOf(false) },
    )
    HeldSendSheets(ui, sendWarning, warningActions, heatHold, heatActions, compareConfirm, planRunConfirm, controls)
    val composerDraft = ui.composerDraft
    LaunchedEffect(composerDraft) { onDraftChange(composerDraft) }
    DraftEffects(ui, savedDraft, draftEvent, onDraftEvent, draftUndo, feedbackState)
    // Back leaves an edit (restoring the draft) or the Aside switch before it leaves the chat (#319).
    androidx.activity.compose.BackHandler(enabled = ui.editingAny || ui.asideOn) {
        if (ui.editingAny) ui.endEdit() else ui.asideOn = false
    }
    HistorySheets(state, ui, rewindPreview, history)
    val readAloud = rememberChatReadAloud(chatId, state.run.running.takeUnless { state.loading }, state.voice)
    // Reply ready, approval needed, run failed and the like, read by TalkBack wherever focus is (#664).
    val status = rememberChatStatus(chatId, state, modelSilent && state.run.running, onStop)
    ChatInfoSheets(state, ui, sent, onCompact, showSent = onShowSent, hideSent = onHideSent, contextBreakdown = contextBreakdown)
    val listState = rememberLazyListState()
    val live = rememberLiveTranscript(state, listState, streamingText, reasoningText, holdPosition = ui.focus != null)
    val scope = rememberCoroutineScope()
    TranscriptEffects(state, live.follower, ui, branches, focusAsk, focusMessageId)
    val receiptActions = rememberReceiptActions(listState, state.rows, scope, ui, workflows, state.usageTarget(), onOpenActivity)
    // Not in an imported archive, nor while the composer is closed (an approval waiting): there'd be nowhere to quote to.
    val quoting = rememberComposerQuotes(quoteActions?.takeIf { state.importedFrom == null }, quotes, feedbackState, available = state.composerOpen)
    // The chat hosts its own messages, so they show above the composer rather than over it.
    ChatFrame(
            feedbackState, title = if (state.loading) "" else shownChatTitle(state.title),
            topBar = { ChatTopBar(state, ui, ChatHeaderSlots(projectHeader, lock, mute, leftovers, waiting, onOpenWaiting), onBack, onSaveExport, chatId) },
            dock = {
                val dock = DockActions(
                    onSend = onSend, onStop = status.stop, onResume = onResume, onDismissMessages = onDismissMessages, onCompact = onCompact,
                    onOpenBrowser = onOpenBrowser, onContinueImported = onContinueImported, onAnswer = onAnswer, onRemember = onRemember,
                    onDenyWithReason = onDenyWithReason, onAnswerQuestion = onAnswerQuestion, onAttach = onAttach,
                    onRemoveAttachment = onRemoveAttachment, onRemovePick = onRemovePick, onVoiceMode = onVoiceMode,
                    controls = controls, queue = queue, branches = branches, asideActions = asideActions, heatActions = heatActions,
                    workflows = workflows, aside = aside, heatServices = heatServices, modelSilent = modelSilent, retirement = retirement, prompts = prompts, syncConflict = syncConflict, syncConflictActions = syncConflictActions,
                    composerTools = ChatComposerTools(mentions, inProject, changes, history),
                    agents = agents, agentActions = agentActions, moveDraft = moveDraft, onUserStopped = status::userStopped, quotes = quoting, backups = backups, onDraftChange = onDraftChange,
                )
                ChatDock(state, ui, live.follower, live.index, dock, onJumpToLatest = { scope.launch { live.follower.resume() } })
            },
            // A hardware keyboard's Esc is the stop button while the task runs (docs/design/adaptive-layout.md).
            modifier = Modifier.stopOnEscape(running = { state.run.running }, onStop = status.stop),
        ) { padding ->
            // The transcript, beside a live panel when one is open.
            // The same instance while its parts are: rows compare it by identity, so a new one would recompose them all.
            val actions = remember(controls, branches, history, changes, queue, receiptActions, readAloud, workflows, onShowSent, sentKept, noted, quoting?.handler) { TranscriptActions(controls, branches, history, changes, queue, receiptActions, readAloud, workflows, onShowSent, sentKept, noted, quoting?.handler) }
            ChatBody(padding, state, ui, LivePanelHost(browserView, onOpenBrowser, onOpenTerminal), TranscriptContent(listState, state.rows, live.index, live.showLive, live.shown, live.half, live.follower), actions, onStarters = prompts?.openStarters, status = status)
    }
}

/** A moved draft's events applied to the box, and Undo for one moved here as the chat's message (docs/design/move-draft.md). */
@Composable
private fun DraftEffects(ui: ChatScreenState, saved: String, event: DraftEvent?, onDone: (DraftEvent) -> Unit, undo: DraftUndoActions?, feedback: LocusFeedbackState) {
    val done by androidx.compose.runtime.rememberUpdatedState(onDone)
    // Text added to the draft while this screen was closed isn't in the box Android restored; what's handed over is an event.
    LaunchedEffect(Unit) { if (event == null) ui.reopen(saved) }
    LaunchedEffect(event) { event?.let { ui.apply(it); done(it) } }
    undo?.let { DraftUndoMessage(it, feedback) { ui.composerDraft } }
}

/**
 * [ChatScreen]'s own state: the composer's text and the edits that borrow it (#319), which sheet or live
 * panel is open, and the search result being brought into view. [ChatScreen] creates each value, so
 * its saved-state key stays there; this reads and writes them for the screen's parts.
 */
@androidx.compose.runtime.Stable
private data class ChatScreenState(
    private val focusState: MutableState<String?>,
    private val flashKeyState: MutableState<String?>,
    private val panelState: MutableState<LivePanelKind?>,
    private val textState: MutableState<String>,
    private val sheetState: MutableState<ControlSheet?>,
    private val temporarySheetState: MutableState<Boolean>,
    private val asideOnState: MutableState<Boolean>,
    private val cancelledPlansState: MutableState<List<String>>,
    private val editingState: MutableState<String?>,
    private val editingQueuedState: MutableState<String?>,
    private val stashedState: MutableState<String?>,
    private val summariseFromState: MutableState<String?>,
    private val reviewedDraftState: MutableState<String?>,
    private val reviewingState: MutableState<Boolean>,
    private val editingSummaryState: MutableState<String?>,
    private val showTokensState: MutableState<Boolean>,
    private val showFailureState: MutableState<Boolean>,
    private val askedBranchState: MutableState<Boolean>,
) {
    var focus by focusState
    var flashKey by flashKeyState
    var panel by panelState
    var text by textState
    var sheet by sheetState
    var temporarySheet by temporarySheetState
    var asideOn by asideOnState
    var cancelledPlans by cancelledPlansState
    var editing by editingState
    var editingQueued by editingQueuedState
    var stashed by stashedState
    var summariseFrom by summariseFromState
    var reviewedDraft by reviewedDraftState
    var reviewing by reviewingState
    var editingSummary by editingSummaryState
    var showTokens by showTokensState
    var showFailure by showFailureState
    var askedBranch by askedBranchState

    /** A message, or a queued one, is being edited in the composer. */
    val editingAny: Boolean get() = editing != null || editingQueued != null

    /** The draft is what the user typed for a new message; while an edit is open, it's the text set aside. */
    val composerDraft: String get() = if (editingAny) stashed.orEmpty() else text

    /**
     * A moved draft: what moved away leaves the box (unless it was typed over meanwhile), what arrived goes after it,
     * and Undo puts back what the box held before.
     */
    fun apply(event: DraftEvent) {
        when (event) {
            is DraftEvent.MovedAway -> if (text == event.text) text = ""
            is DraftEvent.Arrived -> when {
                event.text.isBlank() -> Unit
                editingAny -> stashed = DraftMoves.merged(stashed, event.text)
                else -> text = DraftMoves.merged(text, event.text)
            }
            is DraftEvent.Replaced -> if (editingAny) stashed = event.text else text = event.text
        }
    }

    /** The box as it opens again, with what was added to its [saved] draft meanwhile. */
    fun reopen(saved: String) {
        addedToDraft(composerDraft, saved)?.let { apply(DraftEvent.Arrived(it)) }
    }

    /** The box's text changed to [now]. The draft is kept at once: words being said go in as the chat is left, when no effect runs any more. */
    fun type(now: String, onDraftChange: (String) -> Unit) {
        text = now
        onDraftChange(composerDraft)
    }

    fun beginEdit(edited: String) {
        // The words being said were said for the text that's in the box now.
        MicTurn.giveWay()
        if (editing == null && editingQueued == null) stashed = text
        text = edited
    }

    fun endEdit() {
        MicTurn.giveWay()
        when {
            editingQueued != null -> text = stashed.orEmpty()
            // Closing a message's edit over an empty composer keeps its text, to send as a new message
            // (docs/design/branching.md); a draft that was there comes back instead.
            editing != null -> stashed?.takeIf { it.isNotBlank() }?.let { text = it }
        }
        editing = null
        editingQueued = null
        stashed = null
    }

    /** Nothing was sent: the message goes back into the composer, unless the user has typed since. */
    fun restore(message: String) {
        if (text.isBlank()) text = message
    }

    /**
     * The queued message being edited was sent meanwhile: there's nothing left to change, so stop editing
     * (the typed text stays in the box, to send as a new message or clear).
     */
    fun dropQueuedEdit() {
        editingQueued = null
        // The draft set aside for the edit comes back after the typed text, so neither is lost (#319).
        stashed?.takeIf { it.isNotBlank() && it != text }?.let { text = if (text.isBlank()) it else "$text\n\n$it" }
        stashed = null
    }

    /** The composer's Send: a side question, a queued message's or a message's edit, or a new message. */
    fun send(asideActions: AsideActions, queue: QueueActions, branches: BranchActions, canBranch: Boolean, onSend: (String) -> Unit) {
        val target = editing
        val queuedTarget = editingQueued
        // A side question (`/btw …` or the Aside switch) is answered apart: it never edits,
        // queues or sends anything to the task.
        val side = sideCommandFor(text, asideOn)
        if (side != null) {
            asideActions.ask(side)
            asideOn = false
            text = ""
        } else {
            val sent = when {
                queuedTarget != null -> { queue.edit(queuedTarget, text); true }
                // Not started (the chat got busy, which it says): the text and the edit stay (#339).
                target != null && canBranch -> branches.edit(target, text)
                else -> { onSend(text); true }
            }
            if (sent) {
                text = ""
                // An edit sent: the draft set aside for it comes back.
                endEdit()
            }
        }
    }

    fun togglePanel(kind: LivePanelKind) {
        panel = if (panel == kind) null else kind
    }
}

/** What the transcript shows besides its rows: the turn in progress, and the one pass over the rows (#321). */
private class TranscriptContent(
    val list: LazyListState,
    val rows: List<TranscriptRow>,
    val index: TranscriptIndex,
    val showLive: Boolean,
    val shown: ShownStream,
    /** [LiveTranscript.half]. */
    val half: HalfReply?,
    /** Told about a mouse wheel over the list ([followsWheel]). */
    val follower: TranscriptFollower,
)

/** What the transcript's rows can do. */
private data class TranscriptActions(
    val controls: ChatControlActions,
    val branches: BranchActions,
    val history: HistoryActions,
    val changes: ChangeActions,
    val queue: QueueActions,
    val receipts: ReceiptActions,
    val readAloud: ChatReadAloud,
    val workflows: WorkflowActions,
    /** Opens "What was sent" for a reply's request (its message id). */
    val showSent: (String?) -> Unit,
    val sentKept: (String) -> Boolean,
    val noted: NotedActions,
    /** Quote and Quote reply in the replies (docs/design/quote-reply.md); null where nothing can be quoted. */
    val quote: QuoteHandler? = null,
)

/** The header's slots from the route: the project chip, the lock, and other chats waiting. */
private class ChatHeaderSlots(
    val projectHeader: (@Composable () -> Unit)?,
    val lock: ChatMenuItem?,
    val mute: ChatMenuItem?,
    val leftovers: ChatMenuItem?,
    val waiting: WaitingBannerState?,
    val onOpenWaiting: (String) -> Unit,
)

/** What a live panel needs from the route: the browser's view, and the full-screen browser and terminal. */
private class LivePanelHost(
    val browserView: (@Composable (Modifier) -> Unit)?,
    val onOpenBrowser: () -> Unit,
    val onOpenTerminal: () -> Unit,
)

/** What the dock under the transcript (its cards and the composer) can do, and what it shows besides the chat's state. */
private data class DockActions(
    val onSend: (String) -> Unit,
    val onStop: () -> Unit,
    val onResume: () -> Unit,
    val onDismissMessages: () -> Unit,
    val onCompact: () -> Unit,
    val onOpenBrowser: () -> Unit,
    val onContinueImported: () -> Unit,
    val onAnswer: (String, Boolean) -> Unit,
    val onRemember: (String, dev.locus.core.agent.ApprovalAnswer) -> Unit,
    val onDenyWithReason: ((String, String) -> Unit)?,
    val onAnswerQuestion: (String, dev.locus.core.agent.tools.QuestionAnswer) -> Unit,
    val onAttach: (List<android.net.Uri>) -> kotlinx.coroutines.Deferred<Int>,
    val onRemoveAttachment: (Part.Attachment) -> Unit,
    val onRemovePick: () -> Unit,
    val onVoiceMode: (() -> Unit)?,
    val controls: ChatControlActions,
    val queue: QueueActions,
    val branches: BranchActions,
    val asideActions: AsideActions,
    val heatActions: HeatActions,
    val workflows: WorkflowActions,
    val aside: dev.locus.core.data.agent.SideThread?,
    val heatServices: List<String>,
    val modelSilent: Boolean = false,
    val retirement: RetirementDock? = null,
    val prompts: ComposerPrompts?,
    val composerTools: ChatComposerTools = ChatComposerTools(),
    val agents: AgentPickerData? = null,
    val agentActions: ((draft: () -> String, clear: () -> Unit) -> AgentPickActions)? = null,
    val moveDraft: ((draft: () -> String) -> DraftMoveActions)? = null,
    /** Tells the status line (#664) the user stopped the run some other way than [onStop]: the budget card's Stop. */
    val onUserStopped: () -> Unit = {},
    /** The composer's quotes (docs/design/quote-reply.md); null where nothing can be quoted. */
    val quotes: ComposerQuotes? = null,
    val syncConflict: ChatSyncConflict? = null,
    val syncConflictActions: SyncConflictActions = SyncConflictActions(),
    val backups: ChatBackups? = null,
    /** The composer's unsent text changed ([ChatScreenState.composerDraft]). */
    val onDraftChange: (String) -> Unit = {},
)

/** The `@` list for a chat: the project's folder in a project chat, else the workspace, where its file tools look. */
@Composable
private fun rememberChatMentions(conversationId: String, project: dev.locus.core.model.Project?): ComposerMentions {
    val scope = project?.let { p -> dev.locus.core.model.ChatScopeSpec(p.id, p.folder, p.memoryScope) }
    return rememberComposerMentions(hiltViewModel<ComposerMentionsViewModel>(key = "mentions-$conversationId"), scope)
}

/** What the chat's composer needs for `@` and the built-in `/` commands (docs/design/saved-prompts.md). */
internal class ChatComposerTools(
    val mentions: ComposerMentions? = null,
    val inProject: Boolean = false,
    /** For `/diff`'s sheet: the changes cards' diffs and Undo. */
    val changes: ChangeActions = ChangeActions(),
    /** For `/rewind`: Rewind here's confirm sheet. */
    val history: HistoryActions = HistoryActions(),
)

/**
 * The built-in `/` commands this chat offers now ([SlashCommands.available]) and what the ones that act do;
 * `/diff`'s sheet is drawn here while open.
 */
@Composable
private fun rememberChatCommands(state: ChatUiState, dock: DockActions, ui: ChatScreenState): ComposerCommands {
    val tools = dock.composerTools
    var changesOpen by rememberSaveable { mutableStateOf(false) }
    val changeCards = remember(state.items) { state.items.filterIsInstance<ChatItem.Changes>() }
    val running = state.run.running
    val rewindTo = remember(state.items, state.messageActions, running) {
        SlashCommands.rewindTarget(state.items, state.messageActions, running).takeIf { state.importedFrom == null }
    }
    val context = CommandContext(
        inProject = tools.inProject,
        hasChanges = changeCards.isNotEmpty(),
        rewindTo = rewindTo,
        canSummarise = !running && state.items.size >= 4,
    )
    val openUsage = rememberOpenUsage()
    val usage = state.usageTarget()
    SheetFor(changeCards.takeIf { changesOpen && it.isNotEmpty() }) { ChatChangesSheet(it, tools.changes, onDismiss = { changesOpen = false }) }
    return remember(context, tools, dock.onCompact, ui, openUsage, usage) {
        ComposerCommands(SlashCommands.available(context)) { c ->
            when (c) {
                SlashCommand.DIFF -> changesOpen = true
                SlashCommand.REWIND -> context.rewindTo?.let(tools.history.prepareRewind)
                // The same sheet as the header's meter, which is hidden until something has been counted.
                SlashCommand.CONTEXT -> ui.showTokens = true
                SlashCommand.USAGE -> openUsage?.invoke(usage)
                SlashCommand.SUMMARISE -> dock.onCompact()
                // The others only fill the box (LocusComposer).
                SlashCommand.REVIEW, SlashCommand.TEST, SlashCommand.INIT -> Unit
            }
        }
    }
}

/** The sheets that hold a message before it goes, and what a temporary chat means. */
@Composable
private fun HeldSendSheets(
    ui: ChatScreenState,
    sendWarning: SendWarning?,
    warningActions: SendWarningActions,
    heatHold: HeatHold?,
    heatActions: HeatActions,
    compareConfirm: CompareConfirm?,
    planRunConfirm: PlanRunConfirm?,
    controls: ChatControlActions,
) {
    SheetWhen(ui.temporarySheet) { TemporarySheet(onDismiss = { ui.temporarySheet = false }) }
    SheetFor(sendWarning) { warning ->
        SendWarningDialog(
            warning,
            onSwitch = warningActions.switchAndSend,
            onSendAnyway = warningActions.sendAnyway,
            // Nothing was sent: the message goes back into the composer and the model sheet opens, so the
            // user picks a model and sends again.
            onChooseModel = {
                ui.restore(warning.text)
                warningActions.dismiss()
                ui.sheet = ControlSheet.Model
            },
            // Nothing was sent: the message goes back into the composer.
            onCancel = {
                ui.restore(warning.text)
                warningActions.dismiss()
            },
        )
    }
    SheetFor(heatHold) { hold ->
        HeatHoldSheet(
            hold,
            onLight = heatActions.light,
            onSendAnyway = heatActions.sendAnyway,
            // Nothing was sent: the message goes back into the composer, to send once the phone cools.
            onNotNow = {
                ui.restore(hold.text)
                heatActions.dismiss()
            },
        )
    }
    SheetFor(compareConfirm) { compare ->
        CompareConfirmSheet(
            compare,
            onSend = controls.confirmCompare,
            // Nothing was sent: the message goes back into the composer.
            onCancel = {
                ui.restore(compare.text)
                controls.dismissCompare()
            },
        )
    }
    // Nothing ran: the plan still waits, with its model still picked.
    SheetFor(planRunConfirm) { PlanRunConfirmSheet(it, onRun = controls.confirmPlanRun, onCancel = controls.dismissPlanRun) }
}

/** Rewind here and Summarise from here (docs/design/rewind.md): the confirm sheets and the summary editor. */
@Composable
private fun HistorySheets(state: ChatUiState, ui: ChatScreenState, rewindPreview: dev.locus.core.data.agent.RewindPreview?, history: HistoryActions) {
    val feedback = Locus.feedback
    val leftOut = stringResource(R.string.chat_quote_rewind_left_out, dev.locus.core.agent.QuotedReplies.MAX_QUOTES)
    SheetFor(rewindPreview) { preview ->
        RewindSheet(
            preview,
            onConfirm = {
                history.confirmRewind({ feedback.show(leftOut, Tone.Caution) }) { draft ->
                    // A user message rewound to goes back into the composer, as Edit would put it there.
                    ui.editing = null
                    ui.editingQueued = null
                    ui.text = draft
                }
            },
            onDismiss = history.dismissRewind,
        )
    }
    SummariseFromSheet(state, ui, history)
    SummaryDraftEditor(state, ui, history)
    CheckpointSummaryEditor(state, ui, history)
}

/** Summarise from here's sheet, while it's still offered for its message. */
@Composable
private fun SummariseFromSheet(state: ChatUiState, ui: ChatScreenState, history: HistoryActions) {
    // No longer offered (a run started, the chat moved on): the sheet closes.
    val summariseActions = ui.summariseFrom?.let { state.messageActions[it] }?.takeIf { it.summarise == null && !state.run.running }
    LaunchedEffect(ui.summariseFrom, summariseActions, state.loading) { if (summariseActions == null && !state.loading) ui.summariseFrom = null }
    val fromUser = state.items.any { it is ChatItem.User && it.key == ui.summariseFrom }
    SheetFor(ui.summariseFrom?.let { id -> summariseActions?.let { Triple(id, it, fromUser) } }) { (id, actions, fromUser) ->
        SummariseSheet(
            userMessage = fromUser,
            count = actions.summariseCount,
            onConfirm = { instructions -> ui.summariseFrom = null; history.summariseFrom(id, instructions) },
            onDismiss = { ui.summariseFrom = null },
        )
    }
}

/** A new summary draft opens its editor once; closing it leaves the draft as a card at the end of the chat. */
@Composable
private fun SummaryDraftEditor(state: ChatUiState, ui: ChatScreenState, history: HistoryActions) {
    val draftSummary = state.run.summaryDraft
    val draftKey = draftSummary?.let { "${it.messageId}:${it.text.hashCode()}" }
    LaunchedEffect(draftKey) {
        if (draftKey != null && draftKey != ui.reviewedDraft) {
            ui.reviewedDraft = draftKey
            ui.reviewing = true
        }
    }
    SheetFor(draftSummary?.takeIf { ui.reviewing }) { draft ->
        SummaryEditorSheet(
            initial = draft.text,
            count = draft.replaced,
            review = true,
            onSave = { ui.reviewing = false; history.useSummary(it) },
            onDismiss = { ui.reviewing = false },
            onDiscard = { ui.reviewing = false; history.discardSummary() },
        )
    }
}

/** A checkpoint's summary in the editor, only while the model hasn't read it: the sheet closes once that changes. */
@Composable
private fun CheckpointSummaryEditor(state: ChatUiState, ui: ChatScreenState, history: HistoryActions) {
    val editedCheckpoint = ui.editingSummary?.takeIf { it == state.editableCheckpoint && !state.run.running }
        ?.let { id -> state.items.firstOrNull { it.key == id } as? ChatItem.Checkpoint }
    LaunchedEffect(ui.editingSummary, editedCheckpoint, state.loading) { if (editedCheckpoint == null && !state.loading) ui.editingSummary = null }
    SheetFor(editedCheckpoint) { checkpoint ->
        SummaryEditorSheet(
            initial = checkpoint.summary,
            count = checkpoint.replaced,
            review = false,
            onSave = { ui.editingSummary = null; history.editSummary(checkpoint.key, it) },
            onDismiss = { ui.editingSummary = null },
        )
    }
}

/** The header's context breakdown, "What was sent", and an error's details. */
@Composable
private fun ChatInfoSheets(
    state: ChatUiState,
    ui: ChatScreenState,
    sent: SentState?,
    onCompact: () -> Unit,
    showSent: (String?) -> Unit,
    hideSent: () -> Unit,
    contextBreakdown: suspend () -> dev.locus.core.agent.ContextBreakdown?,
) {
    SheetFor(state.takeIf { ui.showTokens }) { state ->
        val load by androidx.compose.runtime.rememberUpdatedState(contextBreakdown)
        val nothingSent = state.items.isEmpty() && state.tokens.requests == 0 && !state.loading
        // Worked out again when the chat moves on while the sheet is open (a run ending too); the last answer stays meanwhile.
        val breakdown by androidx.compose.runtime.produceState(
            if (nothingSent) BreakdownState.NothingSent else BreakdownState.Loading,
            state.tokens.context, state.items.size, state.run.running, state.tokens.requests, state.loading,
        ) {
            if (state.loading) return@produceState
            value = load()?.let { BreakdownState.Ready(it) } ?: if (nothingSent) BreakdownState.NothingSent else BreakdownState.NotKept
        }
        ContextSheet(
            state.tokens,
            state.provider,
            breakdown,
            ContextSheetActions(
                onCompact = { ui.showTokens = false; onCompact() }.takeIf { !state.run.running && state.items.size >= 4 },
                onShowSent = { ui.showTokens = false; showSent(null) },
                onDismiss = { ui.showTokens = false },
            ),
            state.controls,
        )
    }
    SheetPages(sent) { WhatWasSentSheet(it, onDismiss = hideSent) }
    val failed = state.run.failure?.let { failure -> state.run.error?.let { failure to it } }
    SheetFor(failed?.takeIf { ui.showFailure }) { (failure, message) ->
        FailureDetailsSheet(failure, message, onDismiss = { ui.showFailure = false }, usage = state.limitTarget())
    }
}

/**
 * What the live bubble shows. The runner clears the streamed text as soon as the message is saved, but the
 * saved message reaches us a moment later through the database. Keep showing the streamed text until the
 * transcript changes (or briefly, if it was discarded by a retry), so the reply doesn't vanish and reappear.
 * The live thought's header and reasoning, which the runner clears with the text, are held by the same rule, so
 * the header stays until the saved Thought row takes its place. Derived states (not read here), so per-delta
 * changes only reach the composables that read them.
 */
@Composable
private fun rememberShownStream(items: List<ChatItem>, run: dev.locus.core.data.agent.RunState, streamingText: () -> String, reasoning: () -> String): ShownStream {
    val held = remember { HeldStream() }
    val signature = rememberUpdatedState(items.size to items.lastOrNull()?.key)
    val expiredHold = remember { mutableStateOf<String?>(null) }
    val half = rememberUpdatedState(run.half)
    val shownStream = remember {
        derivedStateOf {
            val live = streamingText()
            when {
                live.isNotEmpty() -> live.also { held.text = it; held.signature = signature.value }
                // Stopped or started over: the text goes on as a half reply, so it isn't held here as well.
                half.value?.text?.startsWith(held.text) == true -> "".also { held.text = "" }
                held.text.isNotEmpty() && held.signature == signature.value && expiredHold.value !== held.text -> held.text
                else -> "".also { held.text = "" }
            }
        }
    }
    val holding by remember { derivedStateOf { streamingText().isEmpty() && shownStream.value.isNotEmpty() } }
    LaunchedEffect(holding) {
        if (holding) {
            val text = held.text
            delay(1_500)
            expiredHold.value = text
        }
    }
    return rememberShownThought(shownStream, held, run, reasoning) { holding }
}

/** [rememberShownStream]'s thought: the live one, else while the text is [holding], the one it last showed. */
@Composable
private fun rememberShownThought(
    text: androidx.compose.runtime.State<String>,
    held: HeldStream,
    run: dev.locus.core.data.agent.RunState,
    reasoning: () -> String,
    holding: () -> Boolean,
): ShownStream {
    val liveRun = rememberUpdatedState(run)
    val liveReasoning = rememberUpdatedState(reasoning)
    val thought = remember {
        derivedStateOf {
            val live = liveRun.value.let { r -> r.thinkingSince?.takeIf { r.running }?.let { LiveThought(it, r.thoughtMs) } }
            when {
                live != null -> live.also { held.thought = it }
                holding() -> held.thought
                else -> null.also { held.thought = null }
            }
        }
    }
    val shownReasoning = remember {
        derivedStateOf {
            val live = liveReasoning.value()
            when {
                live.isNotEmpty() -> live.also { held.reasoning = it }
                holding() -> held.reasoning
                else -> "".also { held.reasoning = "" }
            }
        }
    }
    return remember { ShownStream(text, thought, shownReasoning) }
}

/** What the live turn shows ([rememberShownStream]): its text, its thought's header, the thought's reasoning. */
private class ShownStream(
    val text: androidx.compose.runtime.State<String>,
    val thought: androidx.compose.runtime.State<LiveThought?>,
    val reasoning: androidx.compose.runtime.State<String>,
)

/** The live thought's header: thinking since [since], for [thoughtMs] once it's done. */
private data class LiveThought(val since: Long, val thoughtMs: Long?)

/** The transcript's turn in progress, and how the list follows it. */
private class LiveTranscript(
    /** What the live turn shows ([rememberShownStream]). */
    val shown: ShownStream,
    val showLive: Boolean,
    /** The half-written reply above it or in its place (docs/design/half-replies.md). */
    val half: HalfReply?,
    val index: TranscriptIndex,
    val follower: TranscriptFollower,
)

@Composable
private fun rememberLiveTranscript(state: ChatUiState, listState: LazyListState, streamingText: () -> String, reasoning: () -> String, holdPosition: Boolean): LiveTranscript {
    val rows = state.rows
    val shown = rememberShownStream(state.items, state.run, streamingText, reasoning)
    val shownStream = shown.text
    val hasStream by remember { derivedStateOf { shownStream.value.isNotEmpty() } }
    val showLive = state.run.running || hasStream
    // One pass over the transcript per change, not one per row (#321).
    val index = remember(state.items) { transcriptIndex(state.items) }
    val currentHalf = rememberUpdatedState(state.run.half)
    val half by remember { derivedStateOf { halfBeside(currentHalf.value, shownStream.value) } }
    val itemCount = rows.size + (if (showLive) 1 else 0) + if (half != null) 1 else 0
    val follower = rememberTranscriptFollower(
        list = listState,
        ready = !state.loading && itemCount > 0,
        contentVersion = Triple(rows.size, showLive, state.run.activeTool),
        streamLength = { shownStream.value.length },
        lastUserKey = index.lastUserKey,
        holdPosition = holdPosition,
    )
    return LiveTranscript(shown, showLive, half, index, follower)
}

/**
 * The transcript's effects: bring a search result into view, wash it, stop editing a queued message that
 * went, and close a browser panel with nothing left to show.
 */
@Composable
private fun TranscriptEffects(state: ChatUiState, follower: TranscriptFollower, ui: ChatScreenState, branches: BranchActions, focusAsk: Int, focusMessageId: String?) {
    val rows = state.rows
    val listState = follower.list
    OnFocusAsked(focusAsk) {
        follower.holdHere()
        ui.focus = focusMessageId
        ui.askedBranch = false
    }
    // Bring a search result's message into view: switch to its branch if it's on another one (once),
    // then scroll to its row and wash it briefly so the eye finds it.
    SearchFocusEffect(
        ui.focus, ready = !state.loading, rowsVersion = rows, list = listState,
        indexOf = { target -> rows.indexOfFirst { row -> row.containsKey(target) } },
        onShow = { index ->
            ui.flashKey = rows[index].key
            ui.focus = null
        },
        onMiss = { target ->
            if (!ui.askedBranch) {
                ui.askedBranch = true
                branches.switchTo(target)
            } else {
                ui.focus = null // not in this chat any more (deleted): just show the chat
            }
        },
    )
    // Its own effect: clearing focus above restarts that one, which would cancel the wait.
    FlashEffect(ui.flashKey) { ui.flashKey = null }
    // A queued message being edited was sent meanwhile: stop editing it.
    LaunchedEffect(ui.editingQueued, state.run.queued, state.loading) {
        val id = ui.editingQueued ?: return@LaunchedEffect
        if (!state.loading && state.run.queued.none { it.id == id }) ui.dropQueuedEdit()
    }
    val browsingNow = state.run.activeTool?.isBrowserTool() == true
    // Nothing to show any more (e.g. the app restarted, so no page is open): close the browser panel.
    LaunchedEffect(state.browserHasPage, browsingNow) {
        if (ui.panel == LivePanelKind.Browser && !state.browserHasPage && !browsingNow) ui.panel = null
    }
}

/** A receipt's links: its files and checks scroll to their cards (and wash them briefly); approvals open Activity. */
@Composable
private fun rememberReceiptActions(
    listState: LazyListState,
    rows: List<TranscriptRow>,
    scope: kotlinx.coroutines.CoroutineScope,
    ui: ChatScreenState,
    workflows: WorkflowActions,
    usage: UsageTarget,
    onOpenActivity: (dev.locus.core.model.TaskActivityFilter) -> Unit,
): ReceiptActions {
    val currentRows by rememberUpdatedState(rows)
    return remember(listState, onOpenActivity, workflows, usage) {
        ReceiptActions(
            usage = usage,
            saveWorkflow = workflows.saveFromTask,
            showCard = { key ->
                val index = currentRows.indexOfFirst { it.containsKey(key) }
                if (index >= 0) {
                    scope.launch { listState.animateScrollToItem(index) }
                    ui.flashKey = currentRows[index].key
                }
            },
            openActivity = onOpenActivity,
        )
    }
}

/**
 * The header. The model is shown (and changed) in the composer's bar, so it has just the title, and under
 * it the chat's project (and where its commands run); then what needs a look now (a nearly spent budget, a nearly full
 * memory), Share, and the menu with the rest: the task's budget, the memory in use, mute, what the chat left behind and the lock.
 */
@Composable
private fun ChatTopBar(
    state: ChatUiState,
    ui: ChatScreenState,
    slots: ChatHeaderSlots,
    onBack: () -> Unit,
    onSaveExport: suspend (name: String, file: java.io.File) -> String,
    chatId: String?,
) {
    // The task's spend toward its budget, while one is set and the task runs, opens its use and limits (changes there
    // apply to the next task). It and the memory in use are in the menu until they're nearly used up.
    val budget = state.run.budget?.takeIf { state.run.running }
    val openBudget = { ui.sheet = ControlSheet.Budget }
    val nearBudget = budget?.takeIf { state.run.budgetPause != null || nearlyFull(budgetFraction(it)) }
    val tokens = state.tokens
    val openTokens = { ui.showTokens = true }
    val meters: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = if (nearBudget != null || nearlyFull(tokens.fraction)) {
        {
            nearBudget?.let { BudgetMeterChip(it, openBudget) }
            if (nearlyFull(tokens.fraction)) ContextMeter(tokens.fraction, tokens.context.toLong(), openTokens)
        }
    } else {
        null
    }
    // A temporary chat says so under its title, where a project chip would be (it's never in one).
    val titleHeader: (@Composable () -> Unit)? = when {
        state.importedFrom != null -> ({ ImportedMarker(state.importedFrom) })
        state.controls.temporary -> ({ TemporaryMarker(onClick = { ui.temporarySheet = true }) })
        else -> slots.projectHeader
    }
    ChatHeader(
        shownChatTitle(state.title),
        onBack = onBack,
        status = titleHeader,
        meters = meters,
        actions = {
            // Nothing to share until the chat has a message.
            if (state.items.isNotEmpty()) ShareChatButton(state.title, state.createdAt, state.items, onSaveExport, chatId = chatId)
            ChatMenu(listOfNotNull(budget?.let { budgetMenuItem(it, openBudget) }, tokens.takeIf { it.context > 0 }?.let { memoryMenuItem(it.fraction, it.context.toLong(), openTokens) }, slots.mute.takeIf { state.importedFrom == null }, slots.leftovers.takeIf { state.items.isNotEmpty() }, slots.lock))
        },
        // Other chats waiting for the user sit under the title.
        below = { WaitingChatsSlot(slots.waiting, slots.onOpenWaiting, Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.xs)) },
    )
}

/** Under the header: a new chat's suggestions, or the transcript, optionally beside a live view: above it on phones, beside it on wide screens. */
@Composable
private fun ChatBody(
    padding: PaddingValues,
    state: ChatUiState,
    ui: ChatScreenState,
    host: LivePanelHost,
    content: TranscriptContent,
    actions: TranscriptActions,
    /** Opens the starter prompts from a new chat's suggestions; null where prompts aren't offered. */
    onStarters: (() -> Unit)? = null,
    /** The chat's status line for TalkBack (#664), beside the transcript (a new chat's suggestions have nothing to report). */
    status: ChatStatusState? = null,
) {
    val emptyChat = !state.loading && state.items.isEmpty()
    if (emptyChat && !state.run.running && ui.panel == null) {
        Suggestions(Modifier.padding(padding), onPick = { ui.text = it }, temporary = state.controls.temporary, onStarters = onStarters)
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= ChatSizes.wideLayout
        val panelHeight = maxHeight * 0.42f
        val openPanel = ui.panel
        when {
            openPanel == null -> Transcript(padding.calculateTopPadding(), padding.calculateBottomPadding(), state, ui, content, actions, Modifier.fillMaxSize())
            wide -> Row(Modifier.fillMaxSize()) {
                Transcript(padding.calculateTopPadding(), padding.calculateBottomPadding(), state, ui, content, actions, Modifier.weight(1f).fillMaxHeight())
                LivePanel(
                    openPanel, state, onClose = { ui.panel = null }, onOpenBrowser = host.onOpenBrowser, onOpenTerminal = host.onOpenTerminal, browserView = host.browserView,
                    modifier = Modifier.weight(1f).fillMaxHeight().padding(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding(), end = Spacing.lg),
                )
            }
            else -> Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
                LivePanel(
                    openPanel, state, onClose = { ui.panel = null }, onOpenBrowser = host.onOpenBrowser, onOpenTerminal = host.onOpenTerminal, browserView = host.browserView,
                    modifier = Modifier.fillMaxWidth().height(panelHeight).padding(horizontal = Spacing.lg),
                )
                Transcript(0.dp, padding.calculateBottomPadding(), state, ui, content, actions, Modifier.weight(1f))
            }
        }
        status?.let { ChatStatusRegion(it, Modifier.padding(padding)) }
    }
}

/** The transcript list; [top] and [bottom] keep its ends clear of the header and the dock. */
@Composable
private fun Transcript(
    top: androidx.compose.ui.unit.Dp,
    bottom: androidx.compose.ui.unit.Dp,
    state: ChatUiState,
    ui: ChatScreenState,
    content: TranscriptContent,
    actions: TranscriptActions,
    modifier: Modifier = Modifier,
) {
    // A plan's Edit starts the reply that changes it (#319).
    val planChangePrefix = stringResource(R.string.chat_screen_plan_change_prefix)
    val rowState = rememberRowState(state)
    // Links in the transcript ask first when they could carry data out (LinkGuard); a reply sets its own taint.
    androidx.compose.runtime.CompositionLocalProvider(LocalLinkContext provides state.links, LocalQuoteHandler provides actions.quote) {
        ChatTranscriptList(
            content.list, content.rows, key = { it.key }, contentType = { it.contentType },
            top = top, bottom = bottom, modifier = modifier, flashKey = ui.flashKey, follower = content.follower,
            // Replies swap in for the streamed turn in the same frame: no fade, so nothing flashes.
            instant = { row -> row is TranscriptRow.Single && row.item is ChatItem.Assistant },
            replying = content.showLive,
            trailing = {
                // After a rewind: the later messages are one tap away, on their branch.
                if (state.laterBranch != null && !state.run.running) item(key = "later-branch", contentType = "later-branch") {
                    Box(Modifier.animateItem()) { LaterBranchRow(onShow = { state.laterBranch?.let(actions.branches.switchTo) }) }
                }
                // A summary waiting for review: used only when the user says so.
                state.run.summaryDraft?.let { d ->
                    if (!state.run.running) item(key = "summary-draft", contentType = "summary-draft") {
                        Box(Modifier.animateItem()) { PendingSummaryCard(d, onReview = { ui.reviewing = true }, onDiscard = actions.history.discardSummary) }
                    }
                }
                // Where the live text was, or above the new one: no fade and no glide, as for the live turn.
                content.half?.let { half ->
                    item(key = "half", contentType = "half") {
                        Box(Modifier.animateItem(fadeInSpec = null, placementSpec = null, fadeOutSpec = null)) { HalfReplyRow(half) }
                    }
                }
                if (content.showLive) item(key = "live", contentType = "live") {
                    // Nor does it glide: it grows while the list follows its end, and a glide would trail behind the text.
                    Box(Modifier.animateItem(fadeInSpec = null, placementSpec = null, fadeOutSpec = null)) { LiveTurn(state, content.shown) }
                }
                // Sent while the agent works: they join the chat at its next step (or start the next turn).
                items(state.run.queued, key = { "queued:${it.id}" }, contentType = { "queued" }) { queued ->
                    Box(Modifier.animateItem()) {
                        QueuedBubble(
                            queued,
                            running = state.run.running,
                            editing = ui.editingQueued == queued.id,
                            onEdit = { ui.beginEdit(queued.text); ui.editing = null; ui.editingQueued = queued.id },
                            onCancel = {
                                if (ui.editingQueued == queued.id) ui.endEdit()
                                actions.queue.cancel(queued.id)
                            },
                        )
                    }
                }
            },
        ) { row ->
            when (row) {
                is TranscriptRow.Single -> {
                    val item = row.item
                    // Each row's own part of the chat's state: one message's menu doesn't recompose the others.
                    val own = RowOwn(state.messageActions[item.key] ?: NO_MESSAGE_ACTIONS, content.index.taskByReply[item.key], state.run.activeTool.takeIf { item.showsSteps })
                    TranscriptItem(item, rowState, own, ui, actions, planChangePrefix)
                }
                // Only the group with the running call reads the tool: the others skip as tools start and finish.
                is TranscriptRow.Steps -> StepsGroup(row.steps, activeTool = state.run.activeTool.takeIf { it != null && row.steps.holdsRunning(it) })
                is TranscriptRow.Files -> ChatFilesGroup(remember(row.files) { distinctFiles(row.files.map { it.asChatFile() }) }, row.key)
            }
        }
    }
}

/** Told each row's key whenever its row is composed, for tests that count recompositions; null in the app. */
internal val LocalTranscriptRowProbe = androidx.compose.runtime.staticCompositionLocalOf<((String) -> Unit)?> { null }

/**
 * What every transcript row reads of the chat's state, and nothing else. [rememberRowState] makes a new one only when
 * one of these changes, so a state emission none of them shows (the meters, the tool running, the streamed text's
 * neighbours) passes every row the same instance and unchanged rows skip (docs/design/transcript-reads.md).
 */
@androidx.compose.runtime.Immutable
private class RowState(
    val running: Boolean,
    /** Nothing runs, failed or asks for the user: the latest run's result may take its state's colour. */
    val settled: Boolean,
    val importedFrom: dev.locus.core.model.ChatImportSource?,
    val editableCheckpoint: String?,
    val links: LinkContext,
    /** An approval waits: a plan's buttons wait for it. */
    val approvalWaiting: Boolean,
    val chatModel: String,
    val planRun: CompareChoice?,
    /** The chat's items as they are when read: only a reply's report reads them, on tap. */
    val items: () -> List<ChatItem>,
)

/** One row's own part of the chat's state: its message's history menu, its task (a reply's), the tool running (a step's). */
@androidx.compose.runtime.Immutable
private data class RowOwn(val messageActions: MessageActions, val taskId: String?, val activeTool: String?)

private val NO_MESSAGE_ACTIONS = MessageActions()

/** Whether one of these steps is a call to [tool] still waiting for its result: the only steps that mark it running. */
private fun List<ChatItem>.holdsRunning(tool: String): Boolean = any { step ->
    val call = (step as? ChatItem.ToolCall) ?: (step as? ChatItem.Verification)?.call
    call != null && call.name == tool && call.result == null
}

/** A step shown as a card of its own, which marks the tool running. */
private val ChatItem.showsSteps: Boolean
    get() = this is ChatItem.ToolCall || this is ChatItem.Note || this is ChatItem.Verification || (this is ChatItem.Thought && inSteps)

/** Whether nothing above the composer says something in a state's colour: one filled surface per screen. */
private val ChatUiState.settled: Boolean
    get() = !run.running && run.error == null && run.parked == null && pendingApproval == null && pendingQuestion == null

@Composable
private fun rememberRowState(state: ChatUiState): RowState {
    val items = androidx.compose.runtime.rememberUpdatedState(state.items)
    val c = state.controls
    val settled = state.settled
    return remember(state.run.running, settled, state.importedFrom, state.editableCheckpoint, state.links, state.pendingApproval != null, c.model, c.planRun) {
        RowState(state.run.running, settled, state.importedFrom, state.editableCheckpoint, state.links, state.pendingApproval != null, c.model, c.planRun) { items.value }
    }
}

/** One message's row: the ones with actions here, the rest as cards. */
@Composable
private fun TranscriptItem(
    item: ChatItem,
    state: RowState,
    own: RowOwn,
    ui: ChatScreenState,
    actions: TranscriptActions,
    planChangePrefix: String,
) {
    LocalTranscriptRowProbe.current?.invoke(item.key)
    when (item) {
        is ChatItem.User -> UserRow(item, state, own.messageActions, ui, actions)
        is ChatItem.Assistant -> AssistantRow(item.shown(), state, own, ui, actions)
        is ChatItem.TurnEnd -> if (!state.running && state.importedFrom == null) TurnEndRow(item.turn, onRegenerate = actions.branches.regenerate, onSwitch = actions.branches.switchTo)
        is ChatItem.Checkpoint -> CheckpointCard(
            item,
            onEdit = { ui.editingSummary = item.key }.takeIf { state.editableCheckpoint == item.key && !state.running },
        )
        is ChatItem.Plan -> PlanRow(item, state, ui, actions.controls, planChangePrefix)
        else -> TranscriptCard(item, own.activeTool, state.settled, actions)
    }
}

/** A user message, with Edit, its branches and its history menu. */
@Composable
private fun UserRow(item: ChatItem.User, state: RowState, messageActions: MessageActions, ui: ChatScreenState, actions: TranscriptActions) {
    val leaveOut = LocalLeaveOut.current?.item(item.key)
    LeaveOutFrame(leaveOut, end = true) { UserBubble(
        item.text, item.attachments,
        picked = item.picked,
        quotes = item.quotes,
        onEdit = { ui.beginEdit(item.typed); ui.editingQueued = null; ui.editing = item.key },
        planMode = item.planMode,
        midTask = item.midTask,
        branch = item.branch,
        // Branch actions wait while the agent works: a run continues the branch it started on.
        branchEnabled = !state.running,
        onSwitch = actions.branches.switchTo,
        onFork = { actions.branches.fork(item.key, true) },
        historyMenu = { close ->
            HistoryMenuItems(
                messageActions,
                running = state.running,
                onRewind = { close(); actions.history.prepareRewind(item.key) },
                onSummarise = { close(); ui.summariseFrom = item.key },
                leaveOut = leaveOut,
                close = close,
            )
        },
        archive = state.importedFrom != null,
        onRepeatAsTask = repeatAsTaskOffer(item.typed, state.importedFrom != null, LocalTaskDrafts.current.repeat),
        historyActions = HistoryA11y(
            messageActions,
            running = state.running,
            onRewind = { actions.history.prepareRewind(item.key) },
            onSummarise = { ui.summariseFrom = item.key },
            leaveOut = leaveOut,
        ),
    ) }
}

/** A reply with text: its usage, receipt, branches, history menu, Read aloud and "What was sent". */
@Composable
private fun AssistantRow(item: ChatItem.Assistant, state: RowState, own: RowOwn, ui: ChatScreenState, actions: TranscriptActions) {
    if (item.text.isBlank() && item.pictures.isEmpty()) return
    val leaveOut = LocalLeaveOut.current?.item(item.key)
    androidx.compose.runtime.CompositionLocalProvider(
        LocalLinkContext provides state.links.copy(outsideContent = item.outsideContent),
    ) {
        LeaveOutFrame(leaveOut) { AssistantText(
            item.text, item.usage,
            model = item.model?.takeIf { item.turn?.branch != null },
            compare = item.compare,
            onKeep = { item.compare?.let { c -> item.model?.let { m -> actions.controls.keepAnswer(c.userMessageId, m) } } },
            receipt = item.receipt,
            resultBelow = item.resultBelow,
            receiptActions = actions.receipts,
            speed = item.speed,
            fallbackNote = item.fallbackNote,
            turn = item.turn,
            branchEnabled = !state.running,
            onRegenerate = actions.branches.regenerate,
            onSwitch = actions.branches.switchTo,
            onFork = { actions.branches.fork(item.key, false) },
            historyMenu = { close ->
                HistoryMenuItems(
                    own.messageActions,
                    running = state.running,
                    onRewind = { close(); actions.history.prepareRewind(item.key) },
                    onSummarise = { close(); ui.summariseFrom = item.key },
                    leaveOut = leaveOut,
                    close = close,
                )
            },
            historyActions = HistoryA11y(
                own.messageActions,
                running = state.running,
                onRewind = { actions.history.prepareRewind(item.key) },
                onSummarise = { ui.summariseFrom = item.key },
                leaveOut = leaveOut,
            ),
            archive = state.importedFrom != null,
            onWhatWasSent = { actions.showSent(item.key) },
            whatWasSentKept = { actions.sentKept(item.key) },
            reading = actions.readAloud.reads(item.key),
            onReadAloud = { actions.readAloud.toggle(item.key, item.text) },
            onReadFrom = if (actions.readAloud.available) ({ actions.readAloud.start(item.key, item.text, it) }) else null,
            // The task this reply belongs to: the first receipt after it (a finished task has one).
            onSaveWorkflow = actions.workflows.saveFromTask?.let { save ->
                own.taskId?.let { id -> { save(id) } }
            },
            // Not in an imported archive: those replies weren't written through Locus.
            report = if (state.importedFrom != null) null else ReplyRef(
                replyId = item.key,
                model = reportedModel(item.replyModel),
                prompt = { promptBefore(state.items(), item.key) },
            ),
            // The pages the turn read or found (docs/design/web-sources.md); their taps go through the reply's link check.
            sources = { SourcesRow(item.sources, rowKey = "sources:${item.key}") },
            pictures = item.pictures,
        ) }
    }
}

/** A plan and its Approve, Edit, Cancel and Run with. */
@Composable
private fun PlanRow(item: ChatItem.Plan, state: RowState, ui: ChatScreenState, controls: ChatControlActions, planChangePrefix: String) {
    PlanCard(
        item,
        actionable = item.status == PlanStatus.Waiting && item.key !in ui.cancelledPlans && !state.approvalWaiting,
        onApprove = controls.approvePlan,
        // Only into an empty composer: a draft is never replaced (#319).
        onEdit = { if (ui.text.isBlank()) ui.text = "$planChangePrefix " },
        onCancel = { ui.cancelledPlans = ui.cancelledPlans + item.key; controls.cancelPlan() },
        // Plan mode's "Run with" (docs/design/plan-run.md): an imported archive runs nothing.
        chatModel = state.chatModel,
        runWith = state.planRun,
        onRunWith = { ui.sheet = ControlSheet.PlanRun }.takeIf { state.importedFrom == null },
    )
}

/** The rows that only show what happened: thoughts, steps, drafts, changes and receipts (sent files are [TranscriptRow.Files]). */
@Composable
private fun TranscriptCard(item: ChatItem, activeTool: String?, settled: Boolean, actions: TranscriptActions) {
    when (item) {
        is ChatItem.Thought -> if (item.inSteps) StepsGroup(listOf(item), activeTool = activeTool) else ThoughtRow(item)
        is ChatItem.ToolCall, is ChatItem.Note, is ChatItem.Verification -> StepsGroup(listOf(item), activeTool = activeTool)
        is ChatItem.ProviderDraft -> ProviderDraftCard(item)
        is ChatItem.TaskDraft -> TaskDraftCard(item)
        is ChatItem.FollowUpSet -> FollowUpCard(item)
        is ChatItem.Noted -> NotedRows(item, actions.noted)
        is ChatItem.Changes -> RunResultItem(item.result, actions.receipts, settled, item, actions.changes)
        is ChatItem.Receipt -> if (!item.attached) RunResultItem(item, actions.receipts, settled)
        else -> Unit
    }
}

/**
 * Under the transcript: one solid band under the composer and what's docked to it, with a short fade
 * above, so the transcript never shows through the gaps between cards. The transcript gets the band's
 * height as bottom padding, so its last item ends above it. An imported archive has no composer: a
 * read-only band and "Continue in Locus" instead.
 */
@Composable
private fun ChatDock(
    state: ChatUiState,
    ui: ChatScreenState,
    follower: TranscriptFollower,
    index: TranscriptIndex,
    dock: DockActions,
    onJumpToLatest: () -> Unit,
) {
    val imported = state.importedFrom
    if (imported != null) {
        ImportedDock(imported, state.createdAt, dock.onContinueImported)
        return
    }
    // While something waits for the user, the transcript matters less than answering it: the cards get more of the height.
    val approval = state.pendingApproval != null || state.run.parked?.expired == true
    ChatDockFrame(
        follower,
        onJumpToLatest,
        waiting = approval || state.pendingQuestion != null || state.browserHandoff != null || state.run.budgetPause != null,
        cards = { DockCards(state, ui, dock) },
        composer = { ChatComposer(state, ui, index, dock) },
        request = if (approval) ({ DockApproval(state, dock) }) else null,
    )
}

@Composable
private fun DockApproval(state: ChatUiState, dock: DockActions) =
    DockApprovalCard(state.pendingApproval, state.run.parked, dock.onAnswer, dock.onRemember, dock.onDenyWithReason, dock.controls.dismissParked, dockBannerModifier())

/** The cards above the composer: the run's banners, edits and questions, then follow-ups. */
@Composable
private fun DockCards(state: ChatUiState, ui: ChatScreenState, dock: DockActions) {
    val bannerModifier = dockBannerModifier()
    // In the dock frame's column, which caps and scrolls the cards (ChatDockFrame).
    run {
        RunBanners(state, ui, dock)
        if (dock.modelSilent && state.run.running) ModelSilentBanner(onStop = dock.onStop, onSwitchModel = { ui.sheet = ControlSheet.Model }, bannerModifier)
        state.browserHandoff?.let { HandOverCard(HandOver(it, state.browserCode), dock.onOpenBrowser, bannerModifier) }
        EditingBanners(ui)
        ReviewerBlockChips(state.run.reviewerBlocks, dock.controls.runAnyway, dock.controls.dismissReviewerBlock, bannerModifier)
        state.run.budgetPause?.let { pause -> BudgetPauseCard(pause, state.run.budget, state.usageTarget(), budgetAnswer(dock), bannerModifier) }
        state.pendingQuestion?.let { QuestionCard(it, dock.onAnswerQuestion, bannerModifier) }
        dock.aside?.takeIf { it.open }?.let { thread ->
            SideQuestionCard(thread, running = state.run.running, onDismiss = dock.asideActions.dismiss, onClear = dock.asideActions.clear, modifier = bannerModifier)
        }
        if (dock.heatServices.isNotEmpty()) HeatServicesBanner(dock.heatServices, dock.heatActions, bannerModifier)
        // Until dismissed: the files a sync found changed on both sides, and where this phone's versions went.
        dock.syncConflict?.let { SyncConflictBanner(it, dock.syncConflictActions, bannerModifier) }
        // Side jobs held for heat or battery saver: say so, and let the user run them now.
        state.run.paused?.takeIf { !state.run.running }?.let { PausedChip(it, dock.heatActions.runDeferred) }
        // Follow-ups after a reply. They go as soon as the user types, sends or the agent runs, and
        // slide in and out rather than jumping the dock.
        FollowUps(
            state.run.suggestions,
            visible = !state.run.running && state.pendingApproval == null && state.pendingQuestion == null && ui.text.isBlank(),
            onPick = { dock.onSend(it) },
        )
    }
}

/** The run's banners: stopped with queued messages, an error or notice, unsent messages, or no reply. */
@Composable
private fun RunBanners(state: ChatUiState, ui: ChatScreenState, dock: DockActions) {
    val bannerModifier = dockBannerModifier()
    // After an error or an interrupted run, the transcript is intact: run the model again from where it ends.
    val canResume = !state.run.running && (state.run.interrupted || state.run.error != null)
    val failureActions = FailureActions(
        onDetails = { ui.showFailure = true },
        onCompact = dock.onCompact.takeIf { !state.run.running && state.items.size >= 4 },
        onSwitchModel = { ui.sheet = ControlSheet.Model },
        // A backup the chat's or its project's setting left out: that setting (docs/design/fallbacks.md).
        onBackupLimit = { limit -> dock.backups?.openerFor(limit) { ui.sheet = ControlSheet.Backups } },
        usage = state.limitTarget(),
    )
    // Queued messages that weren't sent (Stop, an error, or Locus closed): send them now or drop them.
    val unsent = if (state.run.running) 0 else state.run.queued.size
    val discardQueued = {
        if (ui.editingQueued != null) ui.endEdit()
        dock.queue.discard()
    }
    val screenOff = state.run.screenOffStop
    if (screenOff != null) {
        ScreenOffBanner(screenOff, dock.heatActions.keepGoing, dock.onDismissMessages, bannerModifier)
    } else if (canResume && unsent > 0) {
        StoppedWithQueuedBanner(state.run, unsent, failureActions, discardQueued, dock.onResume, bannerModifier)
    } else {
        MessagesBanner(
            state.run.error,
            runNotice(LocalResources.current, state.run),
            dock.onDismissMessages,
            bannerModifier,
            onContinue = if (canResume) dock.onResume else null,
            continueLabel = stringResource(if (state.run.error != null) R.string.chat_screen_try_again else R.string.chat_screen_continue),
            failure = state.run.failure,
            failureActions = failureActions,
            errorNote = state.run.errorNote,
        )
        if (unsent > 0) {
            Banner(pluralStringResource(R.plurals.chat_screen_queued_not_sent, unsent, unsent), Tone.Brand, bannerModifier, actionsBelow = true) {
                TextButton(onClick = discardQueued) { Text(stringResource(R.string.chat_screen_discard)) }
                TextButton(onClick = dock.onResume) { Text(stringResource(R.string.chat_screen_send)) }
            }
        }
    }
    val noReply = rememberNoReply(state)
    if (noReply) NoReplyBanner(dock.onResume, bannerModifier, unfinished = state.run.half != null)
    // A retiring model, last: never in place of an error, a notice, unsent messages or "no reply" (one banner at a time).
    RetirementBannerUnlessRunBanner(state, noReply, dock.retirement, bannerModifier, onChooseModel = { ui.sheet = ControlSheet.Model })
}

/**
 * The chat ends on the user's message with nothing running (the error was dismissed, or the reply never
 * came): offer to run it again, e.g. after switching to another model. [unfinished]: part of a reply came, and shows.
 */
@Composable
private fun NoReplyBanner(onResume: () -> Unit, modifier: Modifier = Modifier, unfinished: Boolean = false) {
    Banner(stringResource(if (unfinished) R.string.chat_half_no_reply else R.string.chat_screen_no_reply), Tone.Neutral, modifier) { TextButton(onClick = onResume) { Text(stringResource(R.string.chat_screen_run_again)) } }
}

/** The cards' padding in the dock above the composer. */
private fun dockBannerModifier(): Modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs)

/** One banner for a stopped run with queued messages: Continue runs the chat again and sends them with it. */
@Composable
private fun StoppedWithQueuedBanner(
    run: dev.locus.core.data.agent.RunState,
    unsent: Int,
    failureActions: FailureActions,
    onDiscard: () -> Unit,
    onResume: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Banner(
        stoppedWithQueuedText(LocalResources.current, run.error?.let { runErrorInWords(LocalResources.current, it, run.failure, run.errorNote, inWords = false) }, unsent),
        if (run.error != null) Tone.Critical else Tone.Brand,
        modifier,
        actionsBelow = true,
    ) {
        SettingsActionFor(run.error)
        if (run.failure != null && run.error != null) TextButton(onClick = failureActions.onDetails) { Text(stringResource(R.string.chat_screen_details)) }
        if (run.error != null && run.failure?.suggestSwitchModel == true) failureActions.onSwitchModel?.let { TextButton(onClick = it) { Text(stringResource(R.string.chat_screen_switch_model)) } }
        UsageAction(failureActions.usage)
        TextButton(onClick = onDiscard) { Text(stringResource(R.string.chat_screen_discard)) }
        TextButton(onClick = onResume) { Text(stringResource(R.string.chat_screen_continue)) }
    }
}

/** A message, or a queued one, being edited in the composer: say so, with a way out. */
@Composable
private fun EditingBanners(ui: ChatScreenState) {
    val bannerModifier = dockBannerModifier()
    ui.editing?.let {
        Banner(
            stringResource(R.string.chat_screen_editing_body),
            Tone.Brand,
            bannerModifier,
            title = stringResource(R.string.chat_screen_editing_title),
        ) {
            IconButton(onClick = ui::endEdit) { Icon(LocusIcons.Close, contentDescription = stringResource(R.string.chat_screen_stop_editing)) }
        }
    }
    ui.editingQueued?.let {
        Banner(stringResource(R.string.chat_screen_editing_queued_body), Tone.Brand, bannerModifier, title = stringResource(R.string.chat_screen_editing_queued_title)) {
            IconButton(onClick = ui::endEdit) { Icon(LocusIcons.Close, contentDescription = stringResource(R.string.chat_screen_stop_editing)) }
        }
    }
}

/** Linux services running while the phone is critically hot: the body says so; the title says what to do. The actions wrap at a large font. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun HeatServicesBanner(services: List<String>, heatActions: HeatActions, modifier: Modifier = Modifier) {
    Banner(dev.locus.core.data.device.LinuxHeatAdvice.messageText(services).asString(), Tone.Caution, modifier, title = stringResource(R.string.chat_screen_cool_title), actionsBelow = true) {
        androidx.compose.foundation.layout.FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.End, itemVerticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = heatActions.dismissServices) { Text(stringResource(R.string.chat_screen_not_now)) }
            TextButton(onClick = heatActions.stopServices) { Text(stringResource(R.string.chat_screen_stop_services)) }
        }
    }
}

/** The composer, with its controls, the live panels' toggles and the current turn's checklist. */
@Composable
private fun ChatComposer(state: ChatUiState, ui: ChatScreenState, index: TranscriptIndex, dock: DockActions) {
    val controls = dock.controls
    val commands = rememberChatCommands(state, dock, ui)
    LocusComposer(
        text = ui.text,
        onTextChange = { ui.type(it, dock.onDraftChange) },
        settings = ComposerSettings(
            state.provider, state.providers, state.controls, state.connectors, state.picker,
            taskMeter = state.run.budget?.takeIf { state.run.running },
            agents = dock.agents, backups = dock.backups?.choice,
            voice = state.voice,
        ),
        actions = remember(controls, dock.onAttach, dock.onRemoveAttachment, dock.onRemovePick, dock.onCompact, dock.workflows, dock.onVoiceMode, dock.agentActions, dock.moveDraft, ui.editingAny, dock.backups?.set) {
            ComposerActions(
                setModel = controls.setModel,
                prepareModels = controls.prepareModels,
                toggleFavorite = controls.toggleFavorite,
                changeModels = controls.changeModels,
                reloadModels = controls.reloadModels,
                setDefaultProvider = controls.setDefaultProvider,
                setEffort = controls.setEffort,
                setPlanMode = controls.setPlanMode,
                setToolEnabled = controls.setToolEnabled,
                setBudget = controls.setBudget,
                setMode = controls.setMode, setAuto = controls.setAuto,
                onAttach = dock.onAttach,
                onRemoveAttachment = dock.onRemoveAttachment,
                onRemovePick = dock.onRemovePick,
                onCompact = dock.onCompact,
                onWorkflows = dock.workflows.pick,
                onVoiceMode = dock.onVoiceMode,
                setCompare = controls.setCompare,
                setPlanRun = controls.setPlanRun,
                agents = dock.agentActions?.invoke({ ui.text }, { ui.text = "" }),
                // Not while a sent message is being edited: the box then holds the edit, not the draft.
                moveDraft = dock.moveDraft?.takeIf { !ui.editingAny }?.invoke { ui.text },
                setBackupUse = dock.backups?.set ?: {}, currentText = { ui.text },
            )
        },
        sheet = ui.sheet,
        onSheet = { ui.sheet = it },
        // The live panels' toggles, at the composer's top right while the chat has something in them.
        panels = composerPanels(state, ui, index),
        attachments = state.pendingAttachments,
        picked = state.pendingPick?.let { p -> if (p.host.isBlank()) p.label else "${p.label} · ${p.host}" },
        quotes = dock.quotes,
        running = state.run.running,
        // While the agent works the box stays open: a message queues for its next step, even with an
        // approval waiting. A background helper waiting for approval must not lock the user out either.
        enabled = state.run.running || state.pendingApproval.let { it == null || it.origin != null },
        // A typed message answers the agent's open question.
        answering = state.pendingQuestion != null,
        canCompact = !state.run.running && state.items.size >= 4,
        aside = ui.asideOn,
        onAsideChange = { ui.asideOn = it },
        onSend = { ui.send(dock.asideActions, dock.queue, dock.branches, canBranch = !state.run.running, onSend = dock.onSend) },
        onStop = dock.onStop,
        // The current turn's checklist, while there's something left to do or it's being worked
        // on: one slim row in the composer's top edge rather than a card floating above it.
        prompts = dock.prompts,
        mentions = dock.composerTools.mentions,
        commands = commands,
        // Not over a request that waits: the height is the request's (docs/design/approvals-waiting.md).
        dock = state.todos?.takeIf { state.pendingApproval == null }?.takeIf { todos -> state.run.running || todos.any { it.status != dev.locus.core.model.TodoStatus.COMPLETED } }?.let { todos ->
            { ChecklistStrip(todos) }
        },
    )
}

/**
 * The live panels' toggles. A panel button shows only when its panel has something to show: commands
 * this chat ran (or one running now), and a page actually open in the browser that this chat used (or
 * browsing now). An open panel keeps its button so it can be closed.
 */
@Composable
private fun composerPanels(state: ChatUiState, ui: ChatScreenState, index: TranscriptIndex): List<ComposerPanel> {
    val activeTool = state.run.activeTool
    val toggles = remember(index, activeTool, state.browserHasPage, ui.panel) {
        panelToggles(index, activeTool, state.browserHasPage, ui.panel)
    }
    return listOfNotNull(
        ComposerPanel(
            LocusIcons.Terminal, stringResource(R.string.chat_screen_terminal),
            open = ui.panel == LivePanelKind.Terminal,
            live = activeTool in TERMINAL_TOOLS,
            onToggle = { ui.togglePanel(LivePanelKind.Terminal) },
        ).takeIf { toggles.terminal },
        ComposerPanel(
            LocusIcons.Globe, stringResource(R.string.chat_screen_browser),
            open = ui.panel == LivePanelKind.Browser,
            live = activeTool?.isBrowserTool() == true,
            onToggle = { ui.togglePanel(LivePanelKind.Browser) },
        ).takeIf { toggles.browser },
    )
}

/** Side questions (`/btw`): ask (or reopen), close the card, forget them. */
internal class AsideActions(
    val ask: (SideCommand) -> Unit = {},
    val dismiss: () -> Unit = {},
    val clear: () -> Unit = {},
)

/** A queued message's actions (steer and queue). */
internal class QueueActions(
    val edit: (id: String, text: String) -> Unit = { _, _ -> },
    val cancel: (id: String) -> Unit = {},
    val discard: () -> Unit = {},
)

/** Callbacks for branches: regenerate (from a message id), edit, switch to a sibling, fork (message id, is a user message). */
internal class BranchActions(
    val regenerate: (String) -> Unit = {},
    /** False when the edit wasn't started (the chat was busy); the composer keeps it (#339). */
    val edit: (messageId: String, text: String) -> Boolean = { _, _ -> true },
    val switchTo: (String) -> Unit = {},
    val fork: (messageId: String, userMessage: Boolean) -> Unit = { _, _ -> },
)

/** Rewind here and Summarise from here (docs/design/rewind.md): the menus' entries, their sheets and the summary editor. */
internal class HistoryActions(
    val prepareRewind: (messageId: String) -> Unit = {},
    /** Confirms the open rewind; a user message's text comes back for the composer, and its quotes may push out waiting ones. */
    val confirmRewind: (onQuotesLeftOut: () -> Unit, onDraft: (String) -> Unit) -> Unit = { _, _ -> },
    val dismissRewind: () -> Unit = {},
    val summariseFrom: (messageId: String, instructions: String) -> Unit = { _, _ -> },
    val useSummary: (String) -> Unit = {},
    val discardSummary: () -> Unit = {},
    val editSummary: (checkpointId: String, text: String) -> Unit = { _, _ -> },
)

/** Callbacks for the composer's controls and the plan card. */
internal class ChatControlActions(
    val setModel: (providerId: String, model: String?) -> Unit = { _, _ -> },
    val prepareModels: () -> Unit = {},
    val toggleFavorite: (dev.locus.core.model.ModelRef) -> Unit = {},
    val changeModels: (providerId: String, dev.locus.core.model.PickerChange) -> Unit = { _, _ -> },
    val reloadModels: (providerId: String) -> Unit = {},
    /** New chats start on this provider (a model row's long press, on its default model). */
    val setDefaultProvider: (providerId: String) -> Unit = {},
    val setEffort: (dev.locus.core.model.Effort?) -> Unit = {},
    val setPlanMode: (Boolean) -> Unit = {},
    val setToolEnabled: (key: String, enabled: Boolean) -> Unit = { _, _ -> },
    val setBudget: (dev.locus.core.model.TaskBudget?) -> Unit = {},
    /** Continue (true) or Stop (false) at a budget pause. */
    val answerBudget: (Boolean) -> Unit = {},
    val setMode: (dev.locus.core.model.ChatMode) -> Unit = {},
    val setAuto: (Boolean) -> Unit = {},
    val approvePlan: () -> Unit = {},
    val cancelPlan: () -> Unit = {},
    /** Overrides the safety reviewer for a blocked call (by call id). */
    val runAnyway: (String) -> Unit = {},
    val dismissReviewerBlock: (String) -> Unit = {},
    /** Dismisses the chat's parked approval without answering it, or its card once it expired. */
    val dismissParked: () -> Unit = {},
    /** Compare models (docs/design/compare-models.md): the second model for the next send, or none. */
    val setCompare: (dev.locus.core.model.ModelRef?) -> Unit = {},
    /** "Keep this one" under an answer of a Compare turn: the message it answered and the model that wrote it. */
    val keepAnswer: (userMessageId: String, model: dev.locus.core.model.ModelRef) -> Unit = { _, _ -> },
    /** The comparison's estimate: send it, or not now. */
    val confirmCompare: () -> Unit = {},
    val dismissCompare: () -> Unit = {},
    /** Plan mode's "Run with" (docs/design/plan-run.md): the model the waiting plan runs on, or null for the chat's own. */
    val setPlanRun: (dev.locus.core.model.ModelRef?) -> Unit = {},
    /** Running the plan on another model: approve it, or not now. */
    val confirmPlanRun: () -> Unit = {},
    val dismissPlanRun: () -> Unit = {},
)

/**
 * A turn's work (docs/design/chat-steps.md): tool calls in order, with the model's narration between them as quiet
 * notes. A longer run folds to one line saying what was done ([workLine]). Build and test runs are one row per kind of
 * check however often it ran ([CheckGroupRow]), under the steps; folded, only one that needs a look stays in view.
 */
@Composable
private fun StepsGroup(steps: List<ChatItem>, activeTool: String?) {
    fun running(call: ChatItem.ToolCall) = activeTool == call.name && call.result == null
    // Every call, a verification's included: for the line and memory reads.
    val allCalls = remember(steps) { steps.mapNotNull { (it as? ChatItem.ToolCall) ?: (it as? ChatItem.Verification)?.call } }
    val groups = remember(steps) { checkGroups(steps) }
    // What the step list shows: check runs are in their group's row instead.
    val shown = remember(steps) { steps.filter { checkRunOf(it) == null } }
    val calls = remember(shown) { shown.filterIsInstance<ChatItem.ToolCall>() }
    // Which memory topics these steps read, worked out from the calls as they are (docs/design/memory-search.md).
    val reads = remember(allCalls) { memoryReads(allCalls) }
    LocalTranscriptRowProbe.current?.invoke("steps:" + steps.first().key)

    // A step that only thought (its tool calls were the checklist) needs no card around it.
    if (groups.isEmpty() && calls.isEmpty() && reads.isEmpty() && shown.all { it is ChatItem.Thought }) {
        Column { shown.forEach { ThoughtRow(it as ChatItem.Thought) } }
        return
    }
    val failed = remember(calls) { calls.count { it.result?.isError == true && it.result.decision != ApprovalDecision.USER_DENIED } }
    val latestNote = remember(shown) { shown.lastOrNull { it is ChatItem.Note } as ChatItem.Note? }
    val resources = LocalResources.current
    val line = remember(allCalls, resources) { workLine(resources, workOf(allCalls), allCalls.size) } + leftOutNote(allCalls)
    // Folded, a check that passed is told by the run's result, and one that runs by the live line.
    val open = groups.filter { g -> runState(g.latest, running(g.latest.call)).let { it != RunState.PASSED && !(it == RunState.RUNNING && g.runs.size == 1) } }

    @Composable
    fun Checks(of: List<CheckGroup>) = of.forEach { CheckGroupRow(it, running = ::running) }
    StepsCard(
        firstKey = steps.first().key,
        line = line,
        // Short runs are shown in full; a line would hide as much as it saves.
        collapsible = allCalls.size > SHOWN_IN_FULL,
        failed = failed,
        anyRunning = allCalls.any(::running),
        latestNote = latestNote?.shown(resources),
        folded = if (open.isEmpty()) null else { { Checks(open) } },
        list = {
            shown.forEach { StepRow(it, running = it is ChatItem.ToolCall && running(it)) }
            if (reads.isNotEmpty()) MemoryReadRow(reads)
            Checks(groups)
        },
    )
}

/** A turn with more calls than this folds to its [workLine]. */
internal const val SHOWN_IN_FULL = 2

@Composable
private fun StepRow(step: ChatItem, running: Boolean) {
    when (step) {
        // A helper (sub-agent) is a nested row with its own live state and transcript.
        is ChatItem.ToolCall -> if (step.name == dev.locus.core.model.SubagentTools.SPAWN || step.name == dev.locus.core.model.SubagentTools.SEND) SubagentRow(step) else ToolCallRow(step, running)
        is ChatItem.Note -> if (step.rule != null) RuleNoteRow(step) else StepNote(step.shown(LocalResources.current))
        is ChatItem.Thought -> ThoughtRow(step, Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs))
        else -> Unit
    }
}

/**
 * A turn's work: [collapsible], one line that says what was done ("Read 1 file, changed 3 files, ran 2 commands") and
 * how many steps failed, which opens the [list] in a card under it; folded, the latest narration and what needs a look
 * ([folded]) stay under the line. Otherwise just the list. Nothing here moves: the live line does (docs/design/chat-steps.md).
 * Locus's own steps and a coding agent's tool calls both use it.
 */
@Composable
internal fun StepsCard(
    firstKey: String,
    line: String,
    collapsible: Boolean,
    failed: Int,
    anyRunning: Boolean,
    latestNote: String?,
    list: @Composable () -> Unit,
    folded: (@Composable () -> Unit)? = null,
    /** How the folded work shows [latestNote]; by default plain, without its emphasis and code marks. */
    note: @Composable (String) -> Unit = { n -> SupportingText(n.asNote(), Modifier.padding(horizontal = Spacing.md), maxLines = 2) },
) {
    var expanded by rememberSaveable(firstKey) { mutableStateOf(false) }
    Column {
        if (collapsible) {
            WorkLineRow(line, failed, anyRunning, expanded, onToggle = { expanded = !expanded })
            if (!expanded && latestNote != null) Box(Modifier.padding(top = Spacing.sm)) { note(latestNote) }
            if (!expanded && folded != null) LocusCard(Modifier.padding(top = Spacing.sm), contentPadding = PaddingValues(0.dp)) { folded() }
        }
        // One place for the list, open or folded, so its rows keep their state.
        AnimatedVisibility(!collapsible || expanded) {
            LocusCard(Modifier.padding(top = if (collapsible) Spacing.sm else 0.dp), contentPadding = PaddingValues(0.dp)) { list() }
        }
    }
}

/** The work's line: as wide as its words, so it reads as a button and not as a card. */
@Composable
private fun WorkLineRow(line: String, failed: Int, anyRunning: Boolean, expanded: Boolean, onToggle: () -> Unit) {
    val failedText = if (failed > 0) pluralStringResource(R.plurals.chat_screen_n_failed, failed, failed) else null
    val spoken = listOfNotNull(line, failedText, stringResource(R.string.chat_screen_working).takeIf { anyRunning }).joinToString(", ")
    val state = stringResource(if (expanded) R.string.chat_changes_expanded else R.string.chat_changes_collapsed)
    val hideShow = stringResource(if (expanded) R.string.chat_screen_hide_steps else R.string.chat_screen_show_steps)
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer) {
        Row(
            Modifier.clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = hideShow, onClick = onToggle)
                .heightIn(min = Sizes.touchTarget)
                .padding(horizontal = Spacing.lg, vertical = Spacing.md)
                .semantics {
                    contentDescription = spoken
                    stateDescription = state
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(line, Modifier.weight(1f, fill = false), style = LocusType.rowSupporting, fontWeight = FontWeight.Medium)
            if (failedText != null) Text(failedText, Modifier.padding(start = Spacing.sm), style = LocusType.chip, color = Locus.colors.onCriticalContainer)
            Icon(
                if (expanded) LocusIcons.Disclosure else LocusIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier.padding(start = Spacing.sm).size(IconSize.small).rotate(if (expanded) 270f else 0f),
            )
        }
    }
}

/** The model's narration between steps: muted and compact, so it reads as a step, not a reply. */
@Composable
internal fun StepNote(text: String) {
    SupportingText(
        text.asNote(),
        Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm),
        style = LocusType.rowSupporting,
    )
}

/** Narration is shown as plain text: drop the emphasis and code markers it sometimes carries. */
private fun String.asNote(): String = trim().replace("**", "").replace("__", "").replace("`", "")

/** A new chat's suggestion: sent as the user's own message, in the app's language. */
private data class Suggestion(@param:androidx.annotation.StringRes val text: Int, val tool: String)

private val SUGGESTIONS = listOf(
    Suggestion(R.string.chat_screen_suggestion_web, "web_search"),
    Suggestion(R.string.chat_screen_suggestion_script, "run_command"),
    Suggestion(R.string.chat_screen_suggestion_week, "device_calendar_event"),
)

@Composable
private fun Suggestions(modifier: Modifier, onPick: (String) -> Unit, temporary: Boolean = false, onStarters: (() -> Unit)? = null) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md, Alignment.CenterVertically),
    ) {
        Text(stringResource(if (temporary) R.string.chat_screen_temporary_title else R.string.chat_screen_welcome), style = LocusType.screenTitle, modifier = Modifier.entrance(0))
        SupportingText(
            stringResource(if (temporary) R.string.chat_screen_temporary_body else R.string.chat_screen_welcome_body),
            Modifier.padding(bottom = Spacing.md).entrance(1),
            style = LocusType.rowSupporting,
        )
        JoinedList(Modifier.entrance(2)) {
            SUGGESTIONS.forEach { suggestion ->
                piece {
                    val text = stringResource(suggestion.text)
                    SuggestedRow(text, accentFor(suggestion.tool).second) { onPick(text) }
                }
            }
            // More, by what the user does: starter prompts to add, then offered by `/` (docs/design/saved-prompts.md).
            onStarters?.let { open -> piece { SuggestedRow(stringResource(dev.locus.core.ui.R.string.ui_prompt_starters), LocusIcons.Sparkle, open) } }
        }
    }
}

@Composable
private fun SuggestedRow(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) =
    ListRow(text, onClick = onClick, leading = { ShapedIcon(icon, size = IconSize.tileSmall) }, titleMaxLines = Int.MAX_VALUE)

@Composable
internal fun UserBubble(
    text: String,
    attachments: List<Part.Attachment>,
    onEdit: () -> Unit,
    planMode: Boolean = false,
    /** Told to the agent while it worked: a lighter, smaller bubble with a label, inside the task rather than a new turn. */
    midTask: Boolean = false,
    branch: dev.locus.core.model.Branch? = null,
    branchEnabled: Boolean = true,
    onSwitch: (String) -> Unit = {},
    onFork: () -> Unit = {},
    /** Rewind here and Summarise from here ([HistoryMenuItems]); given a way to close the menu first. */
    historyMenu: @Composable (close: () -> Unit) -> Unit = {},
    /** In an imported archive: copy only (no edit or fork); the ‹ i/n › switcher stays. */
    archive: Boolean = false,
    /** The element the user picked in the browser and sent with it. */
    picked: String? = null,
    /** "Repeat as a task": Tasks opens a new task's sheet with this message as its prompt; null where it isn't offered. */
    onRepeatAsTask: (() -> Unit)? = null,
    /** Rewind and Summarise for TalkBack's Actions menu ([userMessageCustomActions]); null where there are none. */
    historyActions: HistoryA11y? = null,
    /** Passages of earlier replies it quoted (docs/design/quote-reply.md), above its text. */
    quotes: List<dev.locus.core.model.QuotedPassage> = emptyList(),
) {
    var menu by remember { mutableStateOf(false) }
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val messageActions = UserMessageActions(
        copy = { scope.launch { clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText("Locus", text))) } },
        edit = onEdit,
        fork = onFork,
        repeatAsTask = onRepeatAsTask,
    )
    val a11yActions = userMessageCustomActions(archive, branchEnabled, messageActions, historyActions)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        SentAttachments(attachments)
        SentPointers(picked, quotes)
        if (planMode) Text(stringResource(R.string.chat_composer_plan_mode), style = LocusType.chip, color = MaterialTheme.colorScheme.primary)
        if (midTask) Text(stringResource(R.string.chat_screen_mid_task), style = LocusType.chip, color = MaterialTheme.colorScheme.primary)
        if (text.isNotBlank()) {
            Surface(
                color = if (midTask) MaterialTheme.colorScheme.primaryContainer.copy(alpha = Emphasis.muted) else MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shape = UserBubbleShape,
                modifier = Modifier.widthIn(max = Sizes.readable),
            ) {
                // Long-press for actions; history is append-only, so "edit" adds a branch beside this message.
                Box {
                    // Long-press only: a tap does nothing, so TalkBack isn't offered one ("double-tap to
                    // activate" on a message that then ignores it); its long-press action opens the menu.
                    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                    val actionsLabel = stringResource(R.string.chat_screen_message_actions)
                    Text(
                        text,
                        Modifier
                            // A short message ("hi") or a one-line mid-task note still makes a 48dp long-press target.
                            .sizeIn(minWidth = Sizes.touchTarget, minHeight = Sizes.touchTarget)
                            .pointerInput(Unit) {
                                detectTapGestures(onLongPress = {
                                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                    menu = true
                                })
                            }
                            .semantics {
                                onLongClick(actionsLabel) { menu = true; true }
                                customActions = a11yActions
                                // Each user turn starts a section for TalkBack's heading navigation; a mid-task note is inside one.
                                if (!midTask) heading()
                            }
                            .wrapContentHeight()
                            .padding(horizontal = Spacing.lg, vertical = if (midTask) Spacing.sm else Spacing.md),
                        // The transcript's text size (Settings → Appearance), as the replies are.
                        style = (if (midTask) LocusType.rowSupporting.copy(textDirection = TextDirection.Content) else LocusType.body).inTranscript(),
                    )
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        UserMessageMenuItems(
                            archive = archive,
                            branchEnabled = branchEnabled,
                            actions = messageActions,
                            historyMenu = historyMenu,
                            close = { menu = false },
                        )
                    }
                }
            }
        }
        branch?.let { BranchSwitcher(it, enabled = branchEnabled, onSwitch = onSwitch) }
    }
}

/**
 * A message the user sent while the agent worked, waiting to join the chat: dimmed, with when it goes,
 * and Edit and Cancel until then ([dev.locus.feature.chat.QueuedBubble], shared with coding-agent chats).
 */
@Composable
private fun QueuedBubble(
    queued: dev.locus.core.data.agent.QueuedMessage,
    running: Boolean,
    editing: Boolean,
    onEdit: () -> Unit,
    onCancel: () -> Unit,
) {
    QueuedBubble(
        text = queued.text,
        label = stringResource(if (running) R.string.chat_screen_queued_running else R.string.chat_screen_queued_idle),
        editing = editing,
        actions = listOf(QueuedAction(stringResource(R.string.chat_screen_edit), onEdit), QueuedAction(stringResource(R.string.chat_screen_cancel), onCancel)),
    ) {
        SentAttachments(queued.attachments)
        queued.result?.let(dev.locus.core.browser.PickedElement::shownIn)?.let { PickedElementChip(it) }
        SentQuotes(queued.quotes.orEmpty())
    }
}

/** ‹ 2/3 › under a message that has alternatives: which one is shown, and the neighbours to switch to. */
@Composable
private fun BranchSwitcher(branch: dev.locus.core.model.Branch, enabled: Boolean, onSwitch: (String) -> Unit) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    val versionLabel = stringResource(R.string.chat_screen_version, branch.index + 1, branch.count)
    Row(verticalAlignment = Alignment.CenterVertically) {
        CompactIconButton(LocusIcons.ChevronLeft, stringResource(R.string.chat_screen_previous), onClick = { branch.previous?.let(onSwitch) }, enabled = enabled && branch.previous != null, tint = tint)
        Text(
            "${branch.index + 1}/${branch.count}",
            style = LocusType.mono,
            color = tint,
            modifier = Modifier.semantics { contentDescription = versionLabel },
        )
        CompactIconButton(LocusIcons.ChevronRight, stringResource(R.string.chat_screen_next), onClick = { branch.next?.let(onSwitch) }, enabled = enabled && branch.next != null, tint = tint)
    }
}

/** A turn that ended without reply text: its branch controls on their own. */
@Composable
private fun TurnEndRow(turn: TurnBranch, onRegenerate: (String) -> Unit, onSwitch: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        // Labelled: a lone arrow under nothing doesn't say what it does. Pulled back so its icon starts on the text's edge.
        TextButton(onClick = { onRegenerate(turn.from) }, modifier = Modifier.offset(x = -Spacing.md)) {
            Icon(LocusIcons.Regenerate, contentDescription = null, modifier = Modifier.size(IconSize.small))
            Text(stringResource(R.string.chat_screen_regenerate), Modifier.padding(start = Spacing.xs))
        }
        turn.branch?.let { BranchSwitcher(it, enabled = true, onSwitch = onSwitch) }
    }
}

/** A reply in another chat of this module (an external agent's): read only, with Copy and Read aloud. */
@Composable
internal fun ArchivedReplyText(text: String, reading: Boolean, onReadAloud: () -> Unit, report: ReplyRef? = null, onReadFrom: ((ReadFrom) -> Unit)? = null) =
    AssistantText(text, archive = true, reading = reading, onReadAloud = onReadAloud, onReadFrom = onReadFrom, report = report)

/**
 * A reply, with quiet actions under it: copy, regenerate, a menu (read aloud, fork, what was sent;
 * long-press on the reply itself selects text), and the ‹ i/n › switcher when the turn has alternatives.
 */
@Composable
internal fun AssistantText(
    text: String,
    usage: TurnUsage? = null,
    /** The task this reply finished: its time and cost join the meta line, which opens it. */
    receipt: dev.locus.core.model.TaskReceipt? = null,
    /** Its time and cost stand in the result under it, so they aren't said here too. */
    resultBelow: Boolean = false,
    receiptActions: ReceiptActions = ReceiptActions(),
    speed: dev.locus.core.ondevice.TurnSpeed? = null,
    /** A backup model wrote this reply: says which, under the reply. */
    fallbackNote: UiText? = null,
    turn: TurnBranch? = null,
    branchEnabled: Boolean = true,
    onRegenerate: (String) -> Unit = {},
    onSwitch: (String) -> Unit = {},
    onFork: () -> Unit = {},
    /** Rewind here and Summarise from here ([HistoryMenuItems]); given a way to close the menu first. */
    historyMenu: @Composable (close: () -> Unit) -> Unit = {},
    /** In an imported archive: no regenerate, fork or "what was sent" (it was never sent from here). */
    archive: Boolean = false,
    onWhatWasSent: () -> Unit = {},
    /** Read when the menu opens: false after a restart or for older replies, whose request isn't kept. */
    whatWasSentKept: () -> Boolean = { true },
    reading: Boolean = false,
    onReadAloud: () -> Unit = {},
    /** Reads it aloud from where a selection begins; null where there is no reader. */
    onReadFrom: ((ReadFrom) -> Unit)? = null,
    /** Save the task this reply ended as a workflow; null when that isn't offered. */
    onSaveWorkflow: (() -> Unit)? = null,
    /** The model that wrote this answer, where the turn has alternatives: a compact label above it. */
    model: dev.locus.core.model.ModelRef? = null,
    /** An answer of a Compare turn: "Keep this one", or "Kept" once picked (docs/design/compare-models.md). */
    compare: ComparePick? = null,
    onKeep: () -> Unit = {},
    /** Report and hide ([LocalReplyReporting]): the reply's id, the message it answered and its model; null where not offered. */
    report: ReplyRef? = null,
    /** Rewind and Summarise for TalkBack's Actions menu ([replyCustomActions]); null where there are none. */
    historyActions: HistoryA11y? = null,
    /** Under the text, above the actions: the pages the turn used ([SourcesRow]). */
    sources: @Composable () -> Unit = {},
    /** The reply's pictures, under its text. Without any text, nothing that needs words (Copy, Read aloud, Quote, Share) is offered. */
    pictures: List<dev.locus.core.model.ToolExtra> = emptyList(),
) {
    val reporting = LocalReplyReporting.current?.takeIf { report != null }
    if (reporting != null && report != null && reporting.isHidden(report.replyId)) {
        HiddenReplyRow(onShow = { reporting.show(report.replyId) })
        return
    }
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val copied = rememberCopyFeedback()
    var menu by remember { mutableStateOf(false) }
    // Here rather than in the menu, whose content is disposed when it closes.
    var shareImage by rememberSaveable { mutableStateOf(false) }
    var showReceipt by rememberSaveable { mutableStateOf(false) }
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    val copyReply: () -> Unit = {
        scope.launch {
            clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText("Locus", text)))
            copied.copied()
        }
    }
    val shareMarkdown = rememberShareReplyMarkdown(text)
    // Quote reply where this chat quotes (not an imported archive, not while the composer is away).
    val quoter = LocalQuoteHandler.current?.takeIf { text.isNotBlank() }
    val a11yActions = replyCustomActions(
        ReplyA11y(
            text = text,
            archive = archive,
            copy = copyReply,
            regenerate = if (turn != null && branchEnabled) ({ onRegenerate(turn.from) }) else null,
            reading = reading,
            readAloud = onReadAloud,
            shareMarkdown = shareMarkdown,
            shareImage = { shareImage = true },
            fork = onFork,
            history = historyActions,
            saveWorkflow = onSaveWorkflow,
            receipt = if (receipt != null) ({ showReceipt = true }) else null,
            whatWasSent = onWhatWasSent,
            report = if (reporting != null && report != null) ({ reporting.report(report.target(reporting.conversationId, text)) }) else null,
            quote = quoter?.let { q -> { q.quoteReply(text) } },
        ),
    )
    // Compact buttons, pulled left so the first icon lines up with the reply's text.
    val action = Modifier.offset(x = -Spacing.lg)
    // One quiet fact (the task's cost when known, else its time; an on-device reply's speed; the turn's
    // tokens), which opens the details: the run's receipt, or this reply's own figures.
    val resources = LocalResources.current
    val meta = if (resultBelow) null else replyFact(resources, usage, speed, receipt)
    val details = remember(usage, speed, resources) { replyDetails(resources, usage, speed) }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val opensDetails = receipt != null || details.isNotEmpty()
    val metaBelow = largeFont()
    val metaText: @Composable (String, Modifier) -> Unit = { line, modifier ->
        SupportingText(
            line,
            modifier.then(
                if (!opensDetails) Modifier
                else Modifier.clip(MaterialTheme.shapes.small)
                    .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = stringResource(R.string.chat_receipt_show_details)) {
                        if (receipt != null) showReceipt = true else showDetails = true
                    }
                    .heightIn(min = Sizes.touchTarget)
                    .wrapContentHeight(Alignment.CenterVertically)
                    .padding(horizontal = Spacing.xs),
            ),
            style = LocusType.mono,
            maxLines = 1,
        )
    }
    Column {
        if (model != null) AnswerModelLabel(model, readOnly = compare?.second == true)
        if (text.isNotBlank()) AssistantMarkdown(text, quotable = true, onReadFrom = onReadFrom)
        ReplyPicturesView(pictures, chatId = reporting?.conversationId)
        if (compare != null && !archive) KeepAnswerRow(compare, enabled = branchEnabled, onKeep = onKeep)
        fallbackNote?.let {
            SupportingText(it.asString(), Modifier.padding(top = Spacing.xs), style = LocusType.mono, maxLines = 4)
        }
        sources()
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (text.isNotBlank()) CompactIconButton(
                if (copied.shown) LocusIcons.Check else LocusIcons.Copy,
                stringResource(if (copied.shown) R.string.chat_screen_copied else R.string.chat_screen_copy_reply),
                onClick = copyReply,
                modifier = action,
                tint = tint,
            )
            if (turn != null && branchEnabled && !archive) {
                CompactIconButton(LocusIcons.Regenerate, stringResource(R.string.chat_screen_regenerate), onClick = { onRegenerate(turn.from) }, modifier = action, tint = tint)
            }
            Box {
                // TalkBack's Actions menu for the reply sits on its own options button: the reply's text isn't one focusable
                // node (Markdown blocks, links and code controls each get focus), and merging it would hide those.
                CompactIconButton(LocusIcons.More, stringResource(R.string.chat_screen_more_reply), onClick = { menu = true }, modifier = action.semantics { customActions = a11yActions }, tint = tint)
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    quoter?.let { q -> QuoteReplyMenuItem { menu = false; q.quoteReply(text) } }
                    if (text.isNotBlank()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(if (reading) R.string.chat_screen_stop_reading else R.string.chat_screen_read_aloud)) },
                            leadingIcon = { Icon(if (reading) LocusIcons.Stop else LocusIcons.Speaker, null) },
                            onClick = { menu = false; onReadAloud() },
                        )
                    }
                    if (text.isNotBlank()) ShareReplyMenuItems(text, shareMarkdown, close = { menu = false }, onImage = { shareImage = true })
                    if (!archive) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.chat_screen_fork)) }, leadingIcon = { Icon(LocusIcons.Branch, null) }, onClick = { menu = false; onFork() })
                        historyMenu { menu = false }
                    }
                    onSaveWorkflow?.let { save ->
                        DropdownMenuItem(text = { Text(stringResource(R.string.chat_receipt_save_workflow)) }, leadingIcon = { Icon(LocusIcons.Play, null) }, onClick = { menu = false; save() })
                    }
                    if (receipt != null) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.chat_receipt_title)) }, leadingIcon = { Icon(LocusIcons.Gauge, null) }, onClick = { menu = false; showReceipt = true })
                    }
                    // Still opens when not kept: the sheet says why it can't be shown.
                    val kept = remember(menu) { menu && whatWasSentKept() }
                    if (!archive) {
                        DropdownMenuItem(
                            text = { Text(stringResource(if (kept) R.string.chat_sent_title else R.string.chat_screen_sent_not_kept)) },
                            leadingIcon = { Icon(LocusIcons.Code, null) },
                            onClick = { menu = false; onWhatWasSent() },
                        )
                    }
                    if (reporting != null && report != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_report_menu)) },
                            leadingIcon = { Icon(LocusIcons.Alert, null) },
                            onClick = { menu = false; reporting.report(report.target(reporting.conversationId, text)) },
                        )
                    }
                }
            }
            turn?.branch?.let { BranchSwitcher(it, enabled = branchEnabled, onSwitch = onSwitch) }
            if (!metaBelow) meta?.let { metaText(it, Modifier.weight(1f, fill = false)) }
        }
        // At a large font the meta takes its own line rather than wrapping beside the buttons.
        if (metaBelow) meta?.let { metaText(it, Modifier) }
        // On its own line, so the usage line beside the actions keeps its room.
        if (reading) ReadingChip(onStop = onReadAloud)
    }
    SheetFor(receipt?.takeIf { showReceipt }) {
        ReceiptSheet(it, receiptActions, onDismiss = { showReceipt = false }, reply = remember(speed, resources) { replyDetails(resources, null, speed) })
    }
    SheetFor(details.takeIf { showDetails && receipt == null && it.isNotEmpty() }) { ReplyDetailsSheet(it, onDismiss = { showDetails = false }) }
    SheetWhen(shareImage) { ShareReplyImageSheet(text, chatId = reporting?.conversationId, onDismiss = { shareImage = false }) }
}


/** One tool call: its kind's tile, what it did in plain words, and its state. Tap for the details. */
@Composable
private fun ToolCallRow(item: ChatItem.ToolCall, running: Boolean) {
    val decision = item.result?.decision
    val refused = decision == ApprovalDecision.USER_DENIED || decision == ApprovalDecision.POLICY_DENIED || decision == ApprovalDecision.REVIEWER_DENIED
    val failed = item.result?.isError == true && !refused
    val done = item.result != null && !failed && !refused
    val out = LocalLeaveOut.current?.item(item.key)?.leftOut == true
    val status = when {
        running -> ToolRowStatus.Running
        out -> ToolRowStatus.Said(stringResource(R.string.chat_leave_out_step), critical = false)
        done -> ToolRowStatus.Done
        else -> ToolRowStatus.Said(
            stringResource(
                when {
                    item.result == null -> R.string.chat_screen_not_run
                    item.name == dev.locus.core.model.AgentControlTools.ASK_USER -> R.string.chat_screen_no_answer
                    decision == ApprovalDecision.USER_DENIED -> R.string.chat_screen_declined
                    decision == ApprovalDecision.POLICY_DENIED -> R.string.chat_screen_blocked
                    decision == ApprovalDecision.REVIEWER_DENIED -> R.string.chat_screen_reviewer_blocked
                    else -> R.string.chat_helper_failed
                },
            ),
            critical = failed,
        )
    }
    ToolStepRow(
        key = item.key,
        icon = accentFor(item.name).second,
        label = localizedToolLabel(item.name, item.argumentsJson, done = done),
        muted = refused || out,
        status = status,
        extras = { expanded ->
            if (item.name == dev.locus.core.model.AgentControlTools.ASK_USER && item.result != null) {
                val answer = if (item.result.isError) null else dev.locus.core.agent.tools.AskUser.shownAnswer(item.result.content)
                SupportingText(
                    answer?.let { stringResource(R.string.chat_screen_answered, it) } ?: stringResource(R.string.chat_screen_not_answered),
                    Modifier.padding(start = IconSize.large + Spacing.sm, top = Spacing.xxs),
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                )
            }
            // The pictures a tool showed the model (view_image, an MCP server's), as it saw them, and those only the user sees.
            item.result?.let { ToolResultPictures(it, Modifier.padding(start = IconSize.large + Spacing.sm, top = Spacing.xs)) }
            // The files a connector's tool returned, saved to the workspace, and its links, never fetched.
            item.result?.let { ToolResultFiles(it, Modifier.padding(start = IconSize.large + Spacing.sm, top = Spacing.xs)) }
            if (item.askedClock) ClockStepAction(item, Modifier.padding(start = IconSize.large + Spacing.sm, top = Spacing.xs))
            // A browser step that ran: what the page looked like then (docs/design/browser.md, "The page as it was").
            if (done && item.name in dev.locus.core.browser.BrowserPages.SHOWS_PAGE) {
                item.result?.let { SeePageAction(it.callId, it, Modifier.padding(start = IconSize.large + Spacing.sm, top = Spacing.xs)) }
            }
        },
        details = {
            CodeBlock(stringResource(R.string.chat_screen_input), prettyJson(item.argumentsJson))
            // The safety envelope around outside text is for the model; the user sees the text itself.
            item.result?.let { CodeBlock(stringResource(R.string.chat_screen_result), dev.locus.core.model.Envelopes.strip(it.content).take(4000)) }
            if (item.result != null) LeaveOutResult(item.key)
        },
    )
}

/** How a step row ends: a still mark while it runs, a done check, or a word ("Declined", "Failed"). */
internal sealed interface ToolRowStatus {
    data object Running : ToolRowStatus
    data object Done : ToolRowStatus
    data class Said(val text: String, val critical: Boolean) : ToolRowStatus
}

/**
 * A step row inside [StepsCard]: the kind's icon, what it did, and its [status]; [extras] show under it
 * always (told whether it's open), [details] when tapped open. Locus's tool calls and an external
 * agent's both use it.
 */
@Composable
internal fun ToolStepRow(
    key: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    muted: Boolean,
    status: ToolRowStatus,
    extras: @Composable androidx.compose.foundation.layout.ColumnScope.(expanded: Boolean) -> Unit = {},
    details: (@Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit)? = null,
    /** How many lines the label takes while the row is closed; open, it shows whole (an agent's command). */
    labelLines: Int = 1,
    /** Opens on a tap even without [details], so a long label can be read whole. */
    expandable: Boolean = false,
    /** The label's `code` spans drawn as inline code, not as backticks (an agent's titles). */
    codeInLabel: Boolean = false,
) {
    var expanded by rememberSaveable(key) { mutableStateOf(false) }
    val opens = details != null || expandable
    // At least a touch target tall, so a row that opens is one; every row, so a card's steps keep one rhythm.
    Column(
        Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)
            .then(if (opens) Modifier.clickable { expanded = !expanded } else Modifier)
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ShapedIcon(icon, size = IconSize.large)
            Text(
                if (codeInLabel) codeSpans(label) else AnnotatedString(label),
                modifier = Modifier.padding(start = Spacing.sm).weight(1f),
                style = LocusType.rowSupporting,
                color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                // At a large font one line has no room for the file a step read.
                maxLines = if (expanded) Int.MAX_VALUE else if (largeFont()) maxOf(labelLines, 2) else labelLines,
                overflow = TextOverflow.Ellipsis,
            )
            when (status) {
                ToolRowStatus.Running -> CurrentMark(stringResource(R.string.chat_checks_running))
                ToolRowStatus.Done -> Icon(LocusIcons.Check, contentDescription = stringResource(R.string.chat_helper_done), modifier = Modifier.size(IconSize.small), tint = Locus.colors.live)
                is ToolRowStatus.Said -> Text(
                    status.text,
                    style = LocusType.chip,
                    color = if (status.critical) Locus.colors.critical else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        extras(expanded)
        if (details != null) {
            AnimatedVisibility(expanded) {
                Column(Modifier.padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) { details() }
            }
        }
    }
}

@Composable
internal fun CodeBlock(label: String, code: String) {
    SupportingText(label, style = LocusType.chip)
    CodeSurface(Modifier.fillMaxWidth()) {
        SelectionContainer { Text(code, Modifier.padding(Spacing.sm), style = LocusType.code) }
    }
}

/** The turn in progress: streamed text so far, then one live line saying what it's doing. */
@Composable
private fun LiveTurn(state: ChatUiState, shown: ShownStream) {
    val half = rememberUpdatedState(state.run.half)
    val streamed = remember(shown) { { liveBeside(half.value, shown.text.value) } }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        // Compare models: whose answer this is while the second model writes, and that it only reads.
        state.run.comparing?.let { ComparingLabel(it) }
        // Plan mode's "Run with": the approved plan runs on another model than the chat's.
        state.run.planRun?.let { PlanRunLabel(it) }
        val thought = shown.thought.value
        val thinking = thought != null && thought.thoughtMs == null
        val reasoning = remember(shown) { { shown.reasoning.value } }
        thought?.let { LiveThinking(reasoning, it.since, it.thoughtMs) }
        // Its own scope: only this reads the text, so a delta recomposes just the bubble.
        LiveText(streamed)
        val hasText by remember { derivedStateOf { replyShows(streamed()) } }
        liveStatus(state, thinking, hasText, LocalResources.current)?.let { (text, tone) ->
            // Live is Locus at work: the one thing in the chat that moves. Anything else waits on the user, still.
            if (tone == Tone.Live) RunningLine(text.asString(), state.run.startedAt, maxLines = if (largeFont()) 2 else 1) else StatusLine(text.asString(), tone)
        }
    }
}

/** The live line under the turn in progress, or null when there's nothing to add. */
internal fun liveStatus(state: ChatUiState, thinking: Boolean, hasText: Boolean, resources: Resources? = null): Pair<UiText, Tone>? = when {
    !state.run.running -> null
    // The budget card above the composer says it, with Stop and Continue.
    state.run.budgetPause != null -> null
    // The approval card above the composer says it, with the buttons.
    state.pendingApproval != null -> null
    state.pendingQuestion != null -> UiText.Res(R.string.chat_screen_waiting_answer) to Tone.Caution
    state.run.toolProgress.isNotEmpty() -> serviceProgress(state.run.toolProgress.values.last()) to Tone.Live
    state.run.activeTool != null -> (runningCheck(state) ?: liveActivity(state.run.activeTool.orEmpty())) to Tone.Live
    // The agent's own progress line (core/agent text), in the user's language when the runner gave it as data.
    state.run.progress.isNotBlank() -> UiText.Plain((resources?.let { runProgress(it, state.run) } ?: state.run.progress).trim().lines().last()) to Tone.Live
    // The thinking block already says it's thinking.
    thinking -> null
    !hasText -> UiText.Res(R.string.chat_screen_thinking) to Tone.Live
    else -> null
}

/** "Running the tests" while the command that runs is a check Locus knows ([Verification.detect]); null for any other. */
private fun runningCheck(state: ChatUiState): UiText? {
    val call = state.items.lastOrNull { it is ChatItem.ToolCall && it.name == state.run.activeTool } as ChatItem.ToolCall? ?: return null
    return when (call.takeIf { it.result == null }?.let(::commandOf)?.let(Verification::detect)?.kind) {
        Verification.Kind.TEST -> UiText.Res(R.string.chat_live_tests)
        Verification.Kind.BUILD -> UiText.Res(R.string.chat_live_build)
        Verification.Kind.CHECK -> UiText.Res(R.string.chat_live_checks)
        null -> null
    }
}

@Composable
private fun LiveText(streamed: () -> String) {
    val text = streamed()
    if (replyShows(text)) StreamingAssistantMarkdown(text, quotable = true)
}


/**
 * What the error banner offers for a model failure ([dev.locus.core.agent.RunFailure]): its Details sheet,
 * and the ways out a repeat suggests. A null action isn't offered (Summarise needs a chat long enough).
 */
internal class FailureActions(
    val onDetails: () -> Unit = {},
    val onCompact: (() -> Unit)? = null,
    val onSwitchModel: (() -> Unit)? = null,
    /**
     * What opens the setting that left backups out ([dev.locus.core.agent.RunFailure.backupLimit]): the chat's sheet or
     * its project's editor; null for a limit with nothing to open, and then no button shows.
     */
    val onBackupLimit: ((dev.locus.core.model.BackupLimit) -> (() -> Unit)?)? = null,
    /** Usage & limits at this provider, for a banner about a limit ([limitTarget]); null for any other. */
    val usage: UsageTarget? = null,
)

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun MessagesBanner(
    error: String?,
    notice: String?,
    onDismiss: () -> Unit,
    modifier: Modifier,
    onContinue: (() -> Unit)? = null,
    continueLabel: String = stringResource(R.string.chat_screen_continue),
    failure: dev.locus.core.agent.RunFailure? = null,
    failureActions: FailureActions = FailureActions(),
    errorNote: dev.locus.core.data.agent.RunNote? = null,
) {
    val shown = error ?: notice ?: return
    val model = failure?.takeIf { error != null }
    val resources = LocalResources.current
    // The advice (a repeat, a usage limit) goes under the error itself.
    // The request id is in Details, not the sentence; a dropped connection is said in words.
    val advice = model?.let { failureAdviceInWords(resources, it) }
    val text = listOfNotNull(
        if (error != null) bannerErrorInWords(resources, shown, failure, errorNote, adviceShown = advice != null) else shown,
        advice,
    ).joinToString("\n\n")
    Banner(text, if (error != null) Tone.Critical else Tone.Neutral, modifier, actionsBelow = model != null || hasSettingsAction(error), onDismiss = onDismiss) {
        if (model == null) {
            SettingsActionFor(error) // "… Add it in Settings → Models." gets "Open Models"
            UsageAction(failureActions.usage)
            onContinue?.let { TextButton(onClick = it) { Text(continueLabel) } }
        } else {
            // Up to six actions: they wrap rather than run off a narrow phone.
            androidx.compose.foundation.layout.FlowRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.End,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsActionFor(error)
                TextButton(onClick = failureActions.onDetails) { Text(stringResource(R.string.chat_screen_details)) }
                if (model.suggestCompact) failureActions.onCompact?.let { TextButton(onClick = it) { Text(stringResource(R.string.chat_screen_summarise_chat)) } }
                if (model.suggestSwitchModel) failureActions.onSwitchModel?.let { TextButton(onClick = it) { Text(stringResource(R.string.chat_screen_switch_model)) } }
                BackupLimitAction(model, failureActions)
                UsageAction(failureActions.usage)
                onContinue?.let { TextButton(onClick = it) { Text(continueLabel) } }
            }
        }
    }
}

/**
 * The one banner when a run stopped (an error, or Locus closed) with messages still queued: "Locus
 * stopped. 2 queued messages weren't sent." The [error] is the run's own (core/agent) text.
 */
internal fun stoppedWithQueuedText(resources: Resources, error: String?, queued: Int): String =
    resources.joinSentences(
        listOf(error ?: resources.getString(R.string.chat_screen_stopped), resources.getQuantityString(R.plurals.chat_screen_queued_not_sent, queued, queued)),
    )

private val prettyPrinter = Json { prettyPrint = true }

private fun prettyJson(json: String): String =
    runCatching { prettyPrinter.encodeToString(JsonObject.serializer(), Json.parseToJsonElement(json) as JsonObject) }.getOrDefault(json)

/** "170k / 200k" in the header when a task has nearly spent its budget or paused at it; tap for this task's use and limits. */
@Composable
private fun BudgetMeterChip(meter: dev.locus.core.agent.BudgetMeter, onClick: () -> Unit) {
    val resources = LocalResources.current
    val text = budgetChip(resources, meter) ?: return
    val spoken = budgetSpokenChip(resources, meter) ?: text
    LocusChip(
        text,
        tone = Tone.Caution,
        onClick = onClick,
        contentDescription = stringResource(R.string.chat_screen_budget_description, spoken),
    )
}

/** The budget card's answer; its Stop is heard by the status line first, so the run's end says Stopped (#664). */
private fun budgetAnswer(dock: DockActions): (Boolean) -> Unit = { go ->
    if (!go) dock.onUserStopped()
    dock.controls.answerBudget(go)
}

/** "Paused at the task budget": which limit, what's been used, with Stop and Continue, and Usage & limits under them. */
@Composable
internal fun BudgetPauseCard(pause: dev.locus.core.data.agent.BudgetPause, meter: dev.locus.core.agent.BudgetMeter?, usage: UsageTarget, onAnswer: (Boolean) -> Unit, modifier: Modifier) = key(pause) {
    val still = rememberStillCard(pause)
    val haptics = dev.locus.core.designsystem.rememberLocusHaptics()
    StateSurface(Tone.Caution, modifier.standsStill(still), quietEnd = dev.locus.core.ui.rememberOpenUsage() != null) {
        StateHeader(stringResource(R.string.chat_screen_budget_paused), Tone.Caution, icon = LocusIcons.Gauge)
        Text(budgetPauseText(LocalResources.current, pause.message, meter, pause.reached), Modifier.padding(vertical = Spacing.md), style = LocusType.rowSupporting)
        JoinedButtons(
            quiet = ButtonSpec(stringResource(R.string.chat_screen_stop), { still.answer { haptics.reject(); onAnswer(false) } }),
            main = ButtonSpec(stringResource(R.string.chat_screen_continue), { still.answer { haptics.confirm(); onAnswer(true) } }),
            modifier = Modifier.pressedOnceStill(still),
        )
        UsageAction(usage)
    }
}

/**
 * "Reached the 200k-token budget for this task. Used …. Continue allows one more of the same." The
 * runner's "Paused: " prefix is dropped, since the card's title already says it paused. The reached
 * limit and the use so far come from core/agent as data ([reached], [meter]), worded in the user's language;
 * a message without its data is shown as it came.
 */
internal fun budgetPauseText(resources: Resources, message: String, meter: dev.locus.core.agent.BudgetMeter?, reached: dev.locus.core.agent.BudgetReached? = null): String {
    val sentence = reached?.takeIf { it.english == message }?.let { budgetReachedSentence(resources, it) }
        ?: message.removePrefix("Paused: ").replaceFirstChar { it.uppercase() }
    val used = meter?.let { resources.getString(R.string.chat_screen_budget_used, budgetUsed(resources, it)) }
    return resources.joinSentences(listOfNotNull(sentence, used, resources.getString(R.string.chat_screen_budget_continue_note)))
}

/** The top bar's context meter: how full the context window is ([fraction]), or the token [count] when the window isn't known. */
@Composable
internal fun ContextMeter(fraction: Float?, count: Long, onClick: () -> Unit) {
    Row(
        Modifier.clip(MaterialTheme.shapes.small).clickable(onClickLabel = stringResource(R.string.chat_tokens_title), onClick = onClick)
            .heightIn(min = Sizes.touchTarget).padding(horizontal = Spacing.sm, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ContextRing(fraction, size = IconSize.small)
        Text(
            memoryValue(fraction, count),
            Modifier.padding(start = Spacing.xs),
            style = LocusType.mono,
            color = fraction?.takeIf(::nearlyFull)?.let { levelColor(it) } ?: MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** Tappable follow-ups after a reply; tapping one sends it. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun FollowUps(ideas: List<String>, visible: Boolean, onPick: (String) -> Unit) {
    // The last ones shown stay while they slide out, so the row doesn't empty before it's gone.
    val last = remember { arrayOf(ideas) }
    if (ideas.isNotEmpty()) last[0] = ideas
    AnimatedVisibility(
        visible = visible && ideas.isNotEmpty(),
        enter = fadeIn(Motion.standard()) + expandVertically(Motion.standard()),
        exit = fadeOut(Motion.quick()) + shrinkVertically(Motion.quick()),
    ) {
        SuggestionRow(last[0], onPick = onPick)
    }
}

/** A compaction checkpoint: older messages above stay readable, but the model now works from this summary. */
@Composable
internal fun CheckpointCard(
    item: ChatItem.Checkpoint,
    /** Edit the summary: only while the model hasn't read it yet (it's the chat's last message); null otherwise. */
    onEdit: (() -> Unit)? = null,
) {
    var open by rememberSaveable(item.key) { mutableStateOf(false) }
    LocusCard(onClick = { open = !open }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(LocusIcons.Note, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(IconSize.medium))
            Text(
                pluralStringResource(R.plurals.chat_screen_summarised, item.replaced, item.replaced),
                Modifier.weight(1f).padding(start = Spacing.sm),
                style = LocusType.cardTitle,
            )
            Text(stringResource(if (open) R.string.chat_screen_hide else R.string.chat_screen_show), style = LocusType.chip, color = MaterialTheme.colorScheme.primary)
        }
        SupportingText(
            joinSentences(
                listOfNotNull(
                    stringResource(
                        when {
                            item.partial -> R.string.chat_screen_summary_note_partial
                            item.keptAfter -> R.string.chat_screen_summary_note_kept_after
                            else -> R.string.chat_screen_summary_note
                        },
                    ),
                    stringResource(R.string.chat_screen_summary_edited).takeIf { item.edited },
                ),
            ),
        )
        AnimatedVisibility(open) { Column(Modifier.padding(top = Spacing.sm)) { AssistantMarkdown(item.summary) } }
        if (onEdit != null) {
            TextButton(onClick = onEdit, modifier = Modifier.offset(x = -Spacing.md)) {
                Icon(LocusIcons.Edit, contentDescription = null, modifier = Modifier.size(IconSize.small))
                Text(stringResource(R.string.chat_screen_summary_edit), Modifier.padding(start = Spacing.xs))
            }
        }
    }
}

/** What a live panel beside the chat shows. */
internal enum class LivePanelKind { Terminal, Browser }

internal fun String.isBrowserTool() = startsWith("browser_")

/** The streamed text kept on screen after the runner clears it, until the saved message arrives; its thought too. */
private class HeldStream {
    var text: String = ""
    var signature: Any? = null
    var thought: LiveThought? = null
    var reasoning: String = ""
}

/** Which live panel toggles the composer shows. */
internal data class PanelToggles(val terminal: Boolean, val browser: Boolean)

/**
 * A panel toggle shows only when its panel has something to show: commands this chat ran (or one running
 * now), and a page actually open in the browser that this chat used (or browsing now). An open terminal
 * panel keeps its toggle so it can be closed.
 */
internal fun panelToggles(items: List<ChatItem>, activeTool: String?, browserHasPage: Boolean, open: LivePanelKind?): PanelToggles =
    panelToggles(transcriptIndex(items), activeTool, browserHasPage, open)

/** The same from a [TranscriptIndex]: no pass over the transcript when only the tool in use changes (#321). */
internal fun panelToggles(index: TranscriptIndex, activeTool: String?, browserHasPage: Boolean, open: LivePanelKind?): PanelToggles {
    val terminal = index.usedTerminal || activeTool in TERMINAL_TOOLS || open == LivePanelKind.Terminal
    val browser = (index.usedBrowser && browserHasPage) || activeTool?.isBrowserTool() == true
    return PanelToggles(terminal, browser)
}

/**
 * What the chat screen needs from the whole transcript, found in one pass each time it changes rather than by
 * each row (#321): [taskByReply] is the task a reply belongs to (the first receipt after it, by the reply's key);
 * [lastUserKey] the newest user message; [usedTerminal] and [usedBrowser] whether the chat ran a command or used
 * the browser. Pure.
 */
internal data class TranscriptIndex(
    val taskByReply: Map<String, String>,
    val lastUserKey: String?,
    val usedTerminal: Boolean,
    val usedBrowser: Boolean,
)

internal fun transcriptIndex(items: List<ChatItem>): TranscriptIndex {
    val tasks = HashMap<String, String>()
    var nextTask: String? = null
    var lastUser: String? = null
    var terminal = false
    var browser = false
    for (i in items.indices.reversed()) {
        when (val item = items[i]) {
            is ChatItem.Receipt -> nextTask = item.receipt.taskId
            is ChatItem.Assistant -> nextTask?.let { tasks[item.key] = it }
            is ChatItem.User -> if (lastUser == null) lastUser = item.key
            is ChatItem.ToolCall -> {
                if (item.name in TERMINAL_TOOLS) terminal = true
                if (item.name.isBrowserTool()) browser = true
            }
            is ChatItem.Verification -> terminal = true
            else -> Unit
        }
    }
    return TranscriptIndex(tasks, lastUser, terminal, browser)
}

/**
 * What the live line says while a tool runs; the checklist and plan tools aren't "working with files".
 * Any other tool is named by core/model ([dev.locus.core.model.toolActivity]), in the user's language.
 */
private fun liveActivity(tool: String): UiText = when (tool) {
    dev.locus.core.model.AgentControlTools.TODO_WRITE -> UiText.Res(R.string.chat_screen_live_checklist)
    dev.locus.core.model.AgentControlTools.PLAN_PROPOSE -> UiText.Res(R.string.chat_screen_live_plan)
    else -> toolActivityText(tool)
}

private val TERMINAL_TOOLS = setOf("run_command", "ssh_exec", "ssh_job_start", "ssh_job_status", "ssh_job_stop", "linux_service_start", "linux_service_stop", "linux_service_list", "linux_service_log", "git_inspect", "git_commit", dev.locus.core.model.GitTools.RESTORE_FILE)

/**
 * A live view next to the chat: the browser the agent drives, or a terminal log of every Linux and
 * SSH command in this chat with its output, newest at the bottom.
 */
@Composable
private fun LivePanel(
    kind: LivePanelKind,
    state: ChatUiState,
    onClose: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenTerminal: () -> Unit,
    browserView: (@Composable (Modifier) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    LocusCard(modifier, contentPadding = PaddingValues(0.dp)) {
        // The edge toggles pick the view, so the header just names it: "Terminal", or the page and its address.
        Row(Modifier.fillMaxWidth().padding(start = Spacing.md, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (kind == LivePanelKind.Browser) LocusIcons.Globe else LocusIcons.Terminal,
                contentDescription = null,
                modifier = Modifier.size(IconSize.medium),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(Modifier.weight(1f).padding(horizontal = Spacing.sm)) {
                val url = state.browserUrl.substringAfter("://").removeSuffix("/")
                val browserName = stringResource(R.string.chat_screen_browser)
                val title = when {
                    kind == LivePanelKind.Terminal -> stringResource(R.string.chat_screen_terminal)
                    !state.browserHasPage -> browserName
                    else -> state.browserTitle.ifBlank { url.substringBefore('/').ifBlank { browserName } }
                }
                Text(title, style = LocusType.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (kind == LivePanelKind.Browser && state.browserHasPage && url.isNotEmpty()) {
                    SupportingText(url, style = LocusType.path, maxLines = 1)
                }
            }
            if (kind == LivePanelKind.Browser) {
                TextButton(onClick = onOpenBrowser) { Text(stringResource(R.string.chat_screen_full_screen)) }
            } else {
                // The panel is a log of the agent's commands; this opens a shell for the user.
                TextButton(onClick = onOpenTerminal) { Text(stringResource(R.string.chat_screen_open_terminal)) }
            }
            IconButton(onClick = onClose) { Icon(LocusIcons.Close, contentDescription = stringResource(R.string.chat_screen_close_panel), modifier = Modifier.size(IconSize.medium)) }
        }
        when (kind) {
            LivePanelKind.Terminal -> TerminalLog(state, Modifier.fillMaxSize())
            LivePanelKind.Browser -> if (browserView != null && state.browserHasPage) {
                Box(Modifier.fillMaxSize().clipToBounds()) { browserView(Modifier.fillMaxSize()) }
            } else {
                SupportingText(stringResource(R.string.chat_screen_browser_empty), Modifier.padding(Spacing.lg), style = LocusType.rowSupporting)
            }
        }
    }
}

/** Told "runs" when the terminal log picks its runs out of the chat, and "line:<key>" when it reads a run's arguments; for tests, null in the app. */
internal val LocalTerminalLogProbe = androidx.compose.runtime.staticCompositionLocalOf<((String) -> Unit)?> { null }

@Composable
internal fun TerminalLog(state: ChatUiState, modifier: Modifier) {
    val probe = LocalTerminalLogProbe.current
    // Picked out again only when the chat's items change, not on every state emission (the meters, the progress line).
    val runs = remember(state.items) {
        probe?.invoke("runs")
        state.items.mapNotNull { if (it is ChatItem.Verification) it.call else it as? ChatItem.ToolCall }.filter { it.name in TERMINAL_TOOLS }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(runs.size, runs.lastOrNull()?.result != null) { if (runs.isNotEmpty()) listState.animateScrollToItem(runs.size - 1) }
    if (runs.isEmpty()) {
        SupportingText(
            stringResource(R.string.chat_screen_terminal_empty),
            modifier.padding(Spacing.lg),
            style = LocusType.rowSupporting,
        )
        return
    }
    val terminalBg = if (Locus.isDark) TerminalColors.backgroundDark else TerminalColors.background
    val prompt = TerminalColors.prompt
    val output = TerminalColors.output
    LazyColumn(modifier.background(terminalBg), state = listState, contentPadding = PaddingValues(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        items(runs, key = { it.key }) { run ->
            // A run's arguments don't change once it starts: parsed once while its row is shown.
            val line = remember(run.name, run.argumentsJson) {
                probe?.invoke("line:" + run.key)
                terminalLine(run.name, run.argumentsJson)
            }
            Column {
                Text(line, style = CodeTextStyle, color = prompt)
                val result = run.result
                when {
                    result == null && state.run.activeTool == run.name -> Text(stringResource(R.string.chat_screen_running), style = LocusType.code, color = output.copy(alpha = Emphasis.muted))
                    result == null -> Text(stringResource(R.string.chat_screen_not_run_paren), style = LocusType.code, color = output.copy(alpha = Emphasis.muted))
                    else -> Text(
                        dev.locus.core.agent.UntrustedContent.forDisplay(result.content).take(6_000),
                        style = CodeTextStyle,
                        color = if (result.isError) TerminalColors.error else output,
                    )
                }
            }
        }
    }
}

/** A terminal run as the log's prompt line: "host $ command", from the call's arguments. */
private fun terminalLine(name: String, argumentsJson: String): String {
    val args = runCatching { Json.parseToJsonElement(argumentsJson) as JsonObject }.getOrNull()
    val arg = { k: String -> (args?.get(k) as? kotlinx.serialization.json.JsonPrimitive)?.content }
    val where = arg("host")?.let { "$it" } ?: "locus"
    return "$where \$ ${terminalCommand(name, arg)}"
}

/** What a terminal tool ran, as a shell line or a "#" comment, given its arguments by name. */
private fun terminalCommand(name: String, arg: (String) -> String?): String = when (name) {
    "ssh_job_status" -> "# status of job ${arg("id") ?: "(all)"}"
    "ssh_job_stop" -> "# stop job ${arg("id")}"
    "linux_service_list" -> "# services"
    "linux_service_stop" -> "# stop service ${arg("name")}"
    "linux_service_log" -> "# log of ${arg("name")}"
    "git_inspect" -> "git ${arg("action") ?: "status"}"
    "git_commit" -> "git commit -m \"${arg("message")?.lineSequence()?.firstOrNull().orEmpty()}\""
    dev.locus.core.model.GitTools.RESTORE_FILE -> "git restore --source=HEAD --staged --worktree -- ${arg("path").orEmpty()}"
    else -> arg("command") ?: name
}

/** Why an agent couldn't be picked here, as the chat's feedback, once. */
@Composable
private fun AgentNotice(viewModel: ChatViewModel, feedbackState: dev.locus.core.designsystem.LocusFeedbackState) {
    val notice = viewModel.agentNotice.collectAsStateWithLifecycle().value?.asString() ?: return
    LaunchedEffect(notice) {
        feedbackState.show(notice, Tone.Critical)
        viewModel.agentNoticeShown()
    }
}
