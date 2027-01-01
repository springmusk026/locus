package dev.locus.feature.chat.agents

import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.acp.AgentBrief
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTerminalView
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusFeedbackState
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.rememberLocusFeedbackState
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Part
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.TranscriptFollower
import dev.locus.feature.chat.ChatFrame
import dev.locus.feature.chat.ComposerMentions
import dev.locus.feature.chat.ComposerMentionsViewModel
import dev.locus.feature.chat.ComposerPrompts
import dev.locus.feature.chat.ComposerPromptsViewModel
import dev.locus.feature.chat.FlashEffect
import dev.locus.feature.chat.LinkContext
import dev.locus.feature.chat.LocalOpenWorkspaceFile
import dev.locus.feature.chat.OnFocusAsked
import dev.locus.feature.chat.ScreenOffState
import dev.locus.feature.chat.R
import dev.locus.feature.chat.SearchFocusEffect
import dev.locus.feature.chat.rememberComposerMentions
import dev.locus.feature.chat.rememberComposerPrompts
import dev.locus.feature.chat.rememberChatReadAloud
import dev.locus.feature.chat.rememberTranscriptFollower
import dev.locus.feature.chat.stopOnEscape
import kotlinx.coroutines.launch

/** A chat with an external agent (docs/design/external-agents.md, "The chat"), in the frame every chat shares. */
@Composable
fun ExternalChatRoute(
    chatId: String,
    onBack: () -> Unit,
    onOpenTerminal: (String) -> Unit,
    onOpenLinux: () -> Unit,
    /** Opens a workspace file (relative path) in Locus's viewer, at a line when given. */
    onOpenWorkspaceFile: (String, Int?) -> Unit = { _, _ -> },
    /** Opens another external chat (an earlier session of the agent's). */
    onOpenChat: (String) -> Unit = {},
    /** Opens a new chat with another agent, with a draft for its box (`/acp`). */
    onSwitchChat: (id: String, draft: String?) -> Unit = { _, _ -> },
    /** Text for the box on arrival (a new chat started from another with the box's text); the chat's own draft goes first. */
    draft: String? = null,
    /** Open at this transcript item (a search result). */
    focusMessageId: String? = null,
    /** Goes up each time this open chat is asked for [focusMessageId], so the same item is shown again. */
    focusAsk: Int = 0,
    /** Open voice mode on arrival, once (the Voice shortcut, or the Talk to Locus tile in a chat given to an agent). */
    startVoice: Boolean = false,
    /** Opens the chat's project (the chip under the title). */
    onOpenProject: (String) -> Unit = {},
    viewModel: ExternalChatViewModel = hiltViewModel<ExternalChatViewModel, ExternalChatViewModel.Factory>(key = chatId) { it.create(chatId) },
    mentionsViewModel: ComposerMentionsViewModel = hiltViewModel(key = "external-mentions:$chatId"),
    /** Settings → Voice, for voice mode. */
    voiceSettingsViewModel: AgentVoiceSettingsViewModel = hiltViewModel(),
) {
    // Apart from the live reply and the terminals' output, which only the parts that show them read.
    val state by viewModel.screen.collectAsStateWithLifecycle()
    val streamed = viewModel.streamed.collectAsStateWithLifecycle()
    val terminals = viewModel.terminals.collectAsStateWithLifecycle()
    val liveSteps = viewModel.liveSteps.collectAsStateWithLifecycle()
    val header by viewModel.header.collectAsStateWithLifecycle()
    val title by viewModel.title.collectAsStateWithLifecycle()
    val changed by viewModel.changed.collectAsStateWithLifecycle()
    val install by viewModel.install.collectAsStateWithLifecycle()
    val found by viewModel.found.collectAsStateWithLifecycle()
    val signIn by viewModel.signIn.collectAsStateWithLifecycle()
    val files by viewModel.files.collectAsStateWithLifecycle()
    val attachments by viewModel.attachments.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val quota by viewModel.quota.collectAsStateWithLifecycle()
    val chatCredits by viewModel.chatCredits.collectAsStateWithLifecycle()
    val others by viewModel.others.collectAsStateWithLifecycle()
    val attachNotice by viewModel.attachNotice.collectAsStateWithLifecycle()
    // The `@` list: the session folder's files, for an agent on the phone.
    val where = header?.where
    val mentionScope = (where as? ExternalWhere.Phone)?.folder?.takeIf { it.isNotEmpty() }?.let { ChatScopeSpec(header?.projectId ?: it, it, MemoryScope.PROJECT_AND_GLOBAL) }
    val mentions = rememberComposerMentions(mentionsViewModel, mentionScope).takeIf { where is ExternalWhere.Phone }
    val continueOn = rememberContinueOn(chatId, state, onOpenChat, onOpenTerminal, onOpenLinux)
    val chrome = rememberExternalChrome(chatId, title, viewModel, onOpenChat, onOpenProject, focusMessageId, focusAsk, continueOn)
    // Voice mode (docs/design/voice-mode.md, "Coding-agent chats"): over the chat, talking to this chat's agent.
    val voice = rememberAgentVoice(startVoice, focusAsk)
    val voiceSettings by voiceSettingsViewModel.voice.collectAsStateWithLifecycle()
    val actions = remember(viewModel) { externalActions(viewModel, onBack, onOpenTerminal, onOpenLinux, onOpenWorkspaceFile, onOpenChat, onSwitchChat) }
    AgentReplyReports(chatId, remember(viewModel) { viewModel.let(::ExternalFailures) }) {
    CompositionLocalProvider(LocalOpenWorkspaceFile provides { path -> onOpenWorkspaceFile(path, null) }) {
    AgentVoiceOver(voice, state, header?.spec?.name, actions, voiceSettings, onSend = viewModel::sendSpoken) {
        ExternalChatScreen(
            header = header,
            found = found,
            state = state,
            changed = changed,
            receipts = viewModel.receipts.collectAsStateWithLifecycle().value,
            install = install?.takeIf { it.agentId == header?.spec?.id },
            signIn = signIn,
            // Any file goes: a picture as a picture when the agent takes those, else a copy in its folder it reads.
            actions = actions,
            initialText = remember(viewModel) { viewModel.savedDraft ?: draft.orEmpty() }, draft = rememberAgentDraft(viewModel),
            others = others,
            attachNotice = attachNotice, sendingFile = viewModel.sendingFile.collectAsStateWithLifecycle().value,
            files = files, fullTexts = viewModel.fullTexts.collectAsStateWithLifecycle().value,
            attachments = attachments,
            mentions = mentions,
            sessions = sessions,
            quota = quota, brief = viewModel.brief.state.collectAsStateWithLifecycle().value,
            chatCredits = chatCredits,
            streamingText = remember(streamed) { { streamed.value } },
            terminals = remember(terminals) { { terminals.value } },
            liveSteps = remember(liveSteps) { { liveSteps.value } },
            chrome = chrome,
            voice = voice,
            voiceSettings = voiceSettings ?: VoiceSettings(),
            onOpenWorkspaceFile = onOpenWorkspaceFile,
            quotes = viewModel.quotes.collectAsStateWithLifecycle().value, prompts = rememberComposerPrompts(hiltViewModel<ComposerPromptsViewModel>(key = "external-prompts:$chatId")),
        )
    }
    }
    }
}


/**
 * Says [message] for each of [failures], also one from while the screen was away: the chat list's when a chat couldn't be
 * deleted ([ExternalChatViewModel.deleteFailed]), unless given another.
 */
@Composable
internal fun FailedMessage(
    failures: kotlinx.coroutines.flow.Flow<Unit>,
    message: (android.content.res.Resources) -> String = { it.getQuantityString(R.plurals.chat_select_delete_failed, 1, 1) },
) {
    val say by rememberUpdatedState(message)
    val feedback by rememberUpdatedState(dev.locus.core.designsystem.Locus.feedback)
    val resources by rememberUpdatedState(LocalResources.current)
    LaunchedEffect(failures) {
        failures.collect {
            feedback.show(say(resources), Tone.Critical)
        }
    }
}

/**
 * Report and Hide for the agent's replies (docs/design/report-reply.md), as in a Locus chat, and what the chat couldn't
 * do ([failures]).
 */
@Composable
private fun AgentReplyReports(
    chatId: String,
    failures: ExternalFailures,
    reports: dev.locus.feature.chat.ReplyReportViewModel = hiltViewModel(key = "reports:$chatId"),
    content: @Composable () -> Unit,
) {
    FailedMessage(failures.delete)
    FailedMessage(failures.switchAgent) { it.getString(R.string.external_switch_failed) }
    dev.locus.feature.chat.UndoProblems(failures.undo, dev.locus.core.designsystem.Locus.feedback)
    OpenRefusedMessage(failures.refused, failures.onRefusedDismiss)
    val hiddenReplies by reports.hidden.collectAsStateWithLifecycle()
    val reportSheet by reports.sheet.collectAsStateWithLifecycle()
    val reporting = remember(reports, hiddenReplies, chatId) { reports.reporting(chatId, hiddenReplies) }
    dev.locus.feature.chat.ReplyReportHost(reporting, reportSheet, reports.actions, content)
}

/** What the chat was asked and couldn't do, each said on its screen, also when it was away meanwhile. */
private class ExternalFailures(viewModel: ExternalChatViewModel) {
    /** A delete from this screen. */
    val delete = viewModel.deleteFailed

    /** A switch to another agent that made no chat. */
    val switchAgent = viewModel.switchFailed

    /** Undos that couldn't put everything back. */
    val undo = viewModel.undoProblems

    /** An earlier session refused, said once; [onRefusedDismiss] clears it. */
    val refused = viewModel.refused
    val onRefusedDismiss: () -> Unit = viewModel::refusedShown
}

/** What the chat's controls do, wired to [viewModel] and the app's navigation. */
private fun externalActions(
    viewModel: ExternalChatViewModel,
    onBack: () -> Unit,
    onOpenTerminal: (String) -> Unit,
    onOpenLinux: () -> Unit,
    onOpenWorkspaceFile: (String, Int?) -> Unit,
    onOpenChat: (String) -> Unit,
    onSwitchChat: (String, String?) -> Unit,
) = ExternalChatActions(
    onBack = onBack,
    onSend = viewModel::send,
    onStop = { viewModel.stop() },
    onStopSending = { viewModel.stopSending() },
    onAnswer = { id, option -> viewModel.answer(id, option) },
    onMode = { viewModel.setMode(it) },
    onAuto = { viewModel.setAuto(it) },
    onAuthenticate = { viewModel.authenticate(it) },
    onReconnect = { viewModel.reconnect() },
    onRetry = { viewModel.retry() },
    onDismissFailure = { viewModel.dismissFailure() },
    onTryAnyway = { viewModel.tryAnyway() },
    signIn = SignInActions(
        onStart = viewModel::startSignIn,
        onSubmit = viewModel::submitSignIn,
        onAnswer = viewModel::answerSignIn,
        onCancel = viewModel::cancelSignIn,
        onDismiss = viewModel::dismissSignIn,
        onSignedIn = viewModel::signedIn,
        onTerminal = onOpenTerminal,
    ),
    onInstall = viewModel::install,
    onCancelInstall = { viewModel.cancelInstall() },
    onDismissInstall = { viewModel.dismissInstall() },
    onOpenTerminal = onOpenTerminal,
    onOpenLinux = onOpenLinux,
    onDelete = { viewModel.delete(onBack) },
    changes = viewModel.changeActions,
    onOption = { id, value -> viewModel.setOption(id, value) },
    onAttach = viewModel::attach,
    onRemoveAttachment = viewModel::removeAttachment,
    onStopTerminal = { viewModel.killTerminal(it) },
    onOpenFile = { path, line -> viewModel.workspacePathOf(path)?.let { onOpenWorkspaceFile(it, line) } },
    sessions = SessionsActions(
        onShow = viewModel::showSessions,
        onMore = viewModel::moreSessions,
        onRetry = viewModel::showSessions,
        onHide = viewModel::hideSessions,
        onOpen = { info -> viewModel.openSession(info, onOpenChat) },
        onDelete = viewModel::deleteSession,
    ),
    onRefreshQuota = viewModel::refreshQuota,
    brief = viewModel.brief.actions,
    onDraftChange = viewModel::setDraft,
    onUnadopt = viewModel::unadopt,
    onSwitch = { id, draft -> viewModel.switchTo(id, draft, onSwitchChat) },
    questions = ExternalQuestionActions(onAnswer = viewModel::answerQuestion, onDone = viewModel::dismissQuestion, forms = viewModel.forms),
    unsent = UnsentActions(onResend = { viewModel.resend() }, onDiscard = viewModel::discardUnsent),
    queue = ExternalQueueActions(
        edit = viewModel::editQueued,
        remove = viewModel::removeQueued,
        sendNow = viewModel::sendNow,
        send = { viewModel.resend() },
        discard = viewModel::discardQueue,
    ),
    onDismissAttachNotice = viewModel::dismissAttachNotice,
    cutOff = CutOffActions(onSendAgain = { viewModel.sendAgain() }, onDismiss = { viewModel.dismissCutOff() }),
    quotes = viewModel.quoteActions(), onOpenChat = onOpenChat,
)

@Composable
internal fun ExternalChatScreen(
    header: ExternalChatHeader?,
    found: Boolean?,
    state: ExternalChatState,
    changed: Map<String, List<TrackedChange>>,
    install: AgentInstall?,
    actions: ExternalChatActions,
    signIn: AgentSignIn? = null,
    /** The composer's text to start with (screenshots). */
    initialText: String = "",
    /** Opens on the agent's output sheet (screenshots). */
    initialOutput: Boolean = false,
    /** False: a chat that needs a sign-in opens with its sheet closed, to show the banner (screenshots). */
    signInSheet: Boolean = true,
    files: Map<String, ExternalFileView> = emptyMap(),
    /** The full text of items shortened for storage, by item key, while it's on the phone. */
    fullTexts: Map<String, java.io.File> = emptyMap(),
    attachments: List<Part.Attachment> = emptyList(),
    /** What was added to the box from outside this screen. */
    draft: AgentDraft = AgentDraft(),
    mentions: ComposerMentions? = null,
    /** The earlier sessions sheet; null while closed. */
    sessions: SessionsUi? = null,
    /** The agent's plan quota as known; null: not read. */
    quota: AgentQuotaState? = null,
    /** What the agent is told about where it runs, once read for its sheet. */
    brief: AgentBrief? = null,
    /** Credits this chat's turns used (Kiro). */
    chatCredits: Double? = null,
    /** Opens on the usage sheet (screenshots). */
    initialUsage: Boolean = false,
    now: Long = System.currentTimeMillis(),
    /** The other agents, for `/acp` and their words ("Switch to"). */
    others: List<AgentRow> = emptyList(),
    /** Files that couldn't go to the agent, and why. */
    attachNotice: AttachNotice? = null,
    /** The file being copied or uploaded for a message on its way, by name. */
    sendingFile: String? = null,
    /** The reply being written; a lambda so only the live reply reads (and recomposes on) it. By default from [state]. */
    streamingText: () -> String = { state.streamingText },
    /** The terminals' live output; a lambda for the same reason. */
    terminals: () -> Map<String, ExternalTerminalView> = { state.terminals },
    /** The thought being written and running tool calls' output; a lambda for the same reason. */
    liveSteps: () -> ExternalLiveSteps = { state.liveSteps },
    chrome: ExternalChrome = ExternalChrome(),
    /** Voice mode: opened from the mic's long-press and the + sheet; while it's open, read-aloud stops. */
    voice: AgentVoiceOpen? = null,
    voiceSettings: VoiceSettings = VoiceSettings(),
    /** Opens a workspace file (relative path) at a line: a file link in a reply. */
    onOpenWorkspaceFile: (String, Int?) -> Unit = { _, _ -> },
    feedbackState: LocusFeedbackState = rememberLocusFeedbackState(),
    /** Told each time a row, or the live text in one, is drawn (tests count redraws with it); null in the app. */
    rowProbe: ((String) -> Unit)? = null,
    /** Each finished turn's receipt, by the user's message it answered. */
    receipts: Map<String, dev.locus.core.data.acp.AgentTurnRecord> = emptyMap(),
    /** The passages quoted for the next message (docs/design/quote-reply.md). */
    quotes: List<dev.locus.core.model.QuotedPassage> = emptyList(),
    /** The user's saved prompts, for the box (docs/design/saved-prompts.md). */
    prompts: ComposerPrompts? = null,
) {
    // What the rows and the dock draw: the same from one streamed chunk to the next (a full state from a test is trimmed here).
    val shown = remember(state) { state.forScreen() }
    var text by rememberSaveable { mutableStateOf(initialText) }
    val edit = rememberQueueEdit()
    val setText = rememberDraftBox(draft, edit, text, actions.onDraftChange) { text = it }
    val ui = rememberExternalUi(shown, header, signInSheet, initialOutput, initialUsage, chrome.focusMessageId)
    val plan = header?.let { h -> quotaView(h.spec, (h.where as? ExternalWhere.Ssh)?.hostLabel, quota) }
    val rows = remember(shown.transcript, shown.phase, shown.unsent, shown.queue, shown.queueHeld, shown.steering, shown.permissions, shown.questions, changed, receipts) {
        externalRows(shown, changed, receipts)
    }
    val list = rememberLazyListState()
    val follower = rememberTranscriptFollower(
        list = list,
        ready = rows.isNotEmpty(),
        contentVersion = rows.size to rows.lastOrNull()?.key,
        // Anything written live moves the list along: the reply, a thought, a running tool's output.
        streamLength = { streamingText().length + liveSteps().size },
        lastUserKey = rows.lastOrNull { it is ExternalRow.User }?.key,
        holdPosition = ui.focus != null,
    )
    FocusEffects(ui, chrome, rows, follower)
    val scope = rememberCoroutineScope()
    val quoting = dev.locus.feature.chat.rememberComposerQuotes(actions.quotes, quotes, feedbackState, available = shown.quotable)
    ChatFrame(
        feedbackState, title = header?.title ?: chrome.title,
        topBar = { ExternalTopBar(header, shown, chrome, ui, hasPlan = plan != null, actions, streamingText) },
        dock = {
            if (header != null) {
                val offer = ComposerOffer(
                    attachments = attachments, onAttach = actions.onAttach,
                    onRemoveAttachment = actions.onRemoveAttachment,
                    mentions = mentions, quotes = quoting, prompts = prompts,
                    onOption = { o -> ui.sheet = if (o == null) MODE_SHEET else OPTION_SHEET + o.id },
                    onToggle = { o, on -> actions.onOption(o.id, on.toString()) },
                    switchTo = rememberAgentSwitch(header, shown, others, setText, actions.onSwitch),
                    voice = voiceSettings, currentText = { text }, onVoiceMode = voice?.opener,
                    usage = rememberUsageCommand(header, shown.commands), onAuto = actions.onAuto,
                    // The agent's own `/context` wins: it can say more about its context than Locus can.
                    onContext = { ui.sheet = CONTEXT_SHEET }.takeIf { shown.commands.none { it.word.equals(CONTEXT_SHEET, ignoreCase = true) } },
                )
                val dock = DockParts(DockSheets(onSignIn = { ui.signInOpen = true }, onOutput = { ui.outputOpen = true }), text, setText, offer, attachNotice, edit, sendingFile, chrome.screenOff.takeIf { shown.working })
                ExternalDock(header, shown, actions, dock, follower, onJumpToLatest = { scope.launch { follower.resume() } }) {
                    val editing = edit.editing
                    if (editing != null) {
                        // A queued message's edit: it changes before it goes (or goes as a new message if it went meanwhile).
                        actions.queue.edit(editing, text)
                        edit.end(setText)
                    } else if (sendOrContext(text, offer.onContext, offer.usage?.takeIf { shown.commandsKnown }, actions.onSend)) {
                        // Refused (no session yet): the text stays where it was typed. The saved draft goes too: a command isn't one.
                        setText("")
                    }
                }
            }
        },
        // A hardware keyboard's Esc is the stop button while the agent works (docs/design/adaptive-layout.md).
        modifier = Modifier.stopOnEscape(running = { shown.busy }, onStop = actions.onStop),
    ) { padding ->
        val extras = TranscriptExtras(files, ExternalToolActions(actions.onStopTerminal, actions.onOpenFile), fullTexts, sandboxNote(header, shown))
        val live = LiveParts(streamingText, terminals, liveSteps, rowProbe)
        val body = BodyParts(rows, list, extras, live, ui.flashKey, follower, onPick = setText, openFile = rememberFileOpener(header?.where, onOpenWorkspaceFile), queue = queueRowActions(edit, { text }, setText, actions.queue), quote = quoting?.handler, chatId = chrome.chatId, voice = voiceSettings)
        ChatBody(header, found, shown, actions, padding, body)
    }
    if (header != null) AgentSheets(header, shown, actions, sessions, ui.sheet, UsagePlan(plan, now, chatCredits), brief) { ui.sheet = null }
    ScreenSheets(header, shown, install, signIn, actions, ui)
}

/** Opening at a search result: brought into view once its row is there, then washed for a moment. */
@Composable
private fun FocusEffects(ui: ExternalUi, chrome: ExternalChrome, rows: List<ExternalRow>, follower: TranscriptFollower) {
    OnFocusAsked(chrome.focusAsk) {
        follower.holdHere()
        ui.focus = chrome.focusMessageId
    }
    SearchFocusEffect(
        ui.focus, ready = rows.isNotEmpty(), rowsVersion = rows, list = follower.list,
        indexOf = { target -> rows.indexOfFirst { it.shows(target) } },
        onShow = { index -> ui.flashKey = rows[index].key; ui.focus = null },
        onMiss = { ui.focus = null },
    )
    FlashEffect(ui.flashKey) { ui.flashKey = null }
}

/** Deleting asked first; the sign-in, install and output sheets. */
@Composable
private fun ScreenSheets(header: ExternalChatHeader?, state: ExternalChatState, install: AgentInstall?, signIn: AgentSignIn?, actions: ExternalChatActions, ui: ExternalUi) {
    SheetFor(header?.spec?.name.orEmpty().takeIf { ui.confirmDelete }) { name -> DeleteSheet(name, onDelete = { ui.confirmDelete = false; actions.onDelete() }) { ui.confirmDelete = false } }
    if (header != null) {
        ChatSheets(
            header, state, install, signIn, actions,
            signInOpen = ui.signInOpen && state.phase is ExternalPhase.SignIn,
            outputOpen = ui.outputOpen,
            onCloseSignIn = { ui.signInOpen = false },
            onCloseOutput = { ui.outputOpen = false },
        )
    }
}

/** The transcript's parts, from the screen to its body. */
internal class BodyParts(
    val rows: List<ExternalRow>,
    val list: LazyListState,
    val extras: TranscriptExtras,
    val live: LiveParts,
    val flashKey: String?,
    /** Told about a mouse wheel over the list. */
    val follower: TranscriptFollower,
    /** Puts text in the box (a new chat's starters). */
    val onPick: (String) -> Unit = {},
    /** Opens a file link in a reply ([AgentLink]); null: links go to the link guard. */
    val openFile: ((String) -> Boolean)? = null,
    /** The queued bubbles' buttons. */
    val queue: QueueRowActions = QueueRowActions(),
    /** Quote and Quote reply in the agent's replies; null where nothing can be quoted. */
    val quote: dev.locus.feature.chat.QuoteHandler? = null,
    /** The chat, for read-aloud, which goes on when another is opened. */
    val chatId: String? = null,
    /** Settings → Voice, for read-aloud. */
    val voice: VoiceSettings = VoiceSettings(),
)

@Composable
private fun ChatBody(
    header: ExternalChatHeader?,
    found: Boolean?,
    state: ExternalChatState,
    actions: ExternalChatActions,
    padding: PaddingValues,
    body: BodyParts,
) {
    // As in a Locus chat: a start that opens in this chat shows it with what was said, or that it's gone.
    ReportDrawnWhen { header != null || found == false }
    when {
        found == false -> ErrorState(
            stringResource(R.string.external_gone_title),
            stringResource(R.string.external_gone_body),
            onRetry = null,
            modifier = Modifier.padding(padding),
            action = { MainButton(stringResource(R.string.external_back), actions.onBack) },
        )
        // The chat gate showed its spinner while it looked the chat up: a second one here would flash. The header
        // already has the title; the rest comes in a moment.
        header == null -> if (found == null) Unit else LoadingState(Modifier.padding(padding))
        // A session picked from the agent's list: its messages are on their way, not an empty chat.
        body.rows.isEmpty() && state.earlier -> EarlierMessages(header, state, Modifier.padding(padding).fillMaxSize())
        body.rows.isEmpty() -> EmptyChat(
            header, Modifier.padding(padding).fillMaxSize(),
            onUnadopt = actions.onUnadopt.takeIf { header.adopted && state.queued == null && !state.working },
            commands = state.commands.map { it.word },
            onPick = body.onPick,
        )
        else -> {
            val readAloud = rememberChatReadAloud(body.chatId, body.rows.working, body.voice)
            // The hosts the user named in this chat count as theirs for its links, as in a Locus chat.
            val links = remember(state.transcript.items, body.openFile) {
                LinkContext(outsideContent = true, namedHosts = userHosts(state.transcript.items), openFile = body.openFile)
            }
            val parts = TranscriptParts(
                header.spec.name, actions.changes, body.extras, readAloud, links, body.live,
                workingSince = (state.phase as? ExternalPhase.Working)?.since,
                settled = state.phase == ExternalPhase.Ready && state.permissions.isEmpty() && state.questions.isEmpty() && state.unsent == null,
                reportModel = externalModel(state, header.spec.name), rows = body.rows, queue = body.queue, quote = body.quote, onOpenChat = actions.onOpenChat,
            )
            Transcript(body.rows, body.list, parts, padding.calculateTopPadding(), padding.calculateBottomPadding(), body.flashKey, follower = body.follower)
        }
    }
}

/**
 * Links in the agent's replies to its files (`src/Foo.kt:12`, `/workspace/…`) open in Locus's viewer; one the phone
 * can't open says why instead of doing nothing. Web links keep the normal chat's handling.
 */
@Composable
private fun rememberFileOpener(where: ExternalWhere?, onOpen: (String, Int?) -> Unit): ((String) -> Boolean)? {
    val feedback = dev.locus.core.designsystem.Locus.feedback
    val resources = LocalResources.current
    val open by rememberUpdatedState(onOpen)
    return remember(where, feedback, resources) {
        where?.let { w -> fileOpener(w, open = { p, l -> open(p, l) }, say = { text, tone -> feedback.show(text, tone) }, resources = resources) }
    }
}

/** What a tap on [uri] does in a chat whose agent runs at [where]: open the file, or say why it can't. */
private fun fileOpener(
    where: ExternalWhere,
    open: (String, Int?) -> Unit,
    say: (String, Tone) -> Unit,
    resources: android.content.res.Resources,
): (String) -> Boolean = { uri ->
    when (val link = AgentLink.of(uri, where)) {
        AgentLink.Web -> false
        is AgentLink.Workspace -> true.also { open(link.path, link.line) }
        is AgentLink.Remote -> true.also { say(resources.getString(R.string.external_link_remote, link.path, link.host), Tone.Neutral) }
        is AgentLink.Unreachable -> true.also { say(resources.getString(R.string.external_link_unreachable, link.path), Tone.Caution) }
    }
}

/** The dock's own pieces from the screen: the sheets its banners open, and the box. */
internal class DockParts(
    val sheets: DockSheets,
    val text: String,
    val onTextChange: (String) -> Unit,
    val offer: ComposerOffer,
    val attachNotice: AttachNotice? = null,
    /** The queued message being changed in the box, if any. */
    val edit: QueueEdit? = null,
    /** The file on its way to the agent, by name ([SendingFileLine]). */
    val sendingFile: String? = null,
    val screenOff: ScreenOffState? = null,
)

/** A pending bubble's buttons: Edit takes it into the box; Remove and Send now end an edit of it first. */
private fun queueRowActions(edit: QueueEdit, box: () -> String, setText: (String) -> Unit, queue: ExternalQueueActions): QueueRowActions {
    val leave = { id: String -> if (edit.editing == id) edit.end(setText) }
    return QueueRowActions(
        editing = edit.editing,
        onEdit = { q -> edit.begin(q, box, setText) },
        onRemove = { id -> leave(id); queue.remove(id) },
        onSendNow = { id -> leave(id); queue.sendNow(id) },
    )
}
