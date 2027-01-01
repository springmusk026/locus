package dev.locus.feature.chat.agents

import android.net.Uri
import dev.locus.core.data.acp.AcpConfigOption
import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.model.Part
import dev.locus.feature.chat.ChangeActions
import dev.locus.feature.chat.ComposerMentions
import kotlinx.coroutines.Deferred

/** What the chat can do; the route wires it to [ExternalChatViewModel]. */
internal class ExternalChatActions(
    val onBack: () -> Unit = {},
    /** Sends the box's text; false when it can't go yet (a send is still going out), and the text stays in the box. */
    val onSend: (String) -> Boolean = { true },
    val onStop: () -> Unit = {},
    /** Stops the files being copied or uploaded for a message, which goes back into the box. */
    val onStopSending: () -> Unit = {},
    val onAnswer: (Long, String?) -> Unit = { _, _ -> },
    val onMode: (String) -> Unit = {},
    val onAuto: (Boolean) -> Unit = {},
    val onAuthenticate: (String) -> Unit = {},
    val onReconnect: () -> Unit = {},
    /** Sends the message the agent answered with an error again; closes that error. */
    val onRetry: () -> Unit = {},
    val onDismissFailure: () -> Unit = {},
    /** Starts without Locus's sign-in check (it found no sign-in file, the user knows better). */
    val onTryAnyway: () -> Unit = {},
    /** The sign-in sheet's actions (docs/design/external-agents.md, "Signing in"). */
    val signIn: SignInActions = SignInActions(),
    val onInstall: () -> Unit = {},
    val onCancelInstall: () -> Unit = {},
    val onDismissInstall: () -> Unit = {},
    /** Opens Locus's terminal with this command typed in (a sign-in). */
    val onOpenTerminal: (String) -> Unit = {},
    val onOpenLinux: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val changes: ChangeActions = ChangeActions(),
    /** Sets one of the agent's options to a value ("true" / "false" for a switch). */
    val onOption: (id: String, value: String) -> Unit = { _, _ -> },
    /** Copies pictures in for the next message; null when the agent takes none. */
    val onAttach: ((List<android.net.Uri>) -> kotlinx.coroutines.Deferred<Int>)? = null,
    val onRemoveAttachment: (dev.locus.core.model.Part.Attachment) -> Unit = {},
    /** Stops the agent's command in a terminal. */
    val onStopTerminal: (String) -> Unit = {},
    /** Opens a project file the agent names (`/workspace/…`) in Locus's viewer at a line. */
    val onOpenFile: ((path: String, line: Int?) -> Unit)? = null,
    /** The agent's earlier sessions: open the sheet, load more, close it, open one as its own chat. */
    val sessions: SessionsActions = SessionsActions(),
    /** Reads the agent's plan quota now (the usage sheet's Refresh). */
    val onRefreshQuota: () -> Unit = {},
    /** What the agent is told about where it runs ([AgentBriefSheet]). */
    val brief: BriefActions = BriefActions(),
    /** The box's text changed (kept as the chat's draft). */
    val onDraftChange: (String) -> Unit = {},
    /** Gives a chat that was Locus's back to Locus while nothing was sent (docs/design/unified-agent-chats.md). */
    val onUnadopt: () -> Unit = {},
    /** A new chat with another agent ([agentId]) in the same project, with [draft] in its box (`/acp`, an agent's word). */
    val onSwitch: (agentId: String, draft: String) -> Unit = { _, _ -> },
    /** The agent's questions (elicitation): answered, declined, or an opened link's Done. */
    val questions: ExternalQuestionActions = ExternalQuestionActions(),
    /** The message that didn't reach the agent ([dev.locus.core.data.acp.ExternalChatState.unsent]). */
    val unsent: UnsentActions = UnsentActions(),
    /** Closes the dock's note about files that couldn't go. */
    val onDismissAttachNotice: () -> Unit = {},
    /** The messages queued while the agent works ([dev.locus.core.data.acp.ExternalChatState.queue]). */
    val queue: ExternalQueueActions = ExternalQueueActions(),
    /** The turn the SSH connection dropped in ([dev.locus.core.data.acp.ExternalChatState.cutOff]). */
    val cutOff: CutOffActions = CutOffActions(),
    /** Opens another chat: where this one went on, or goes on from ([HandoffLine]). */
    val onOpenChat: (String) -> Unit = {},
    /** Quoting from the agent's replies and the box's quote cards (docs/design/quote-reply.md); null where nothing is quoted. */
    val quotes: dev.locus.feature.chat.QuoteActions? = null,
)

/** Send again (the cut turn's message as a new one) and Dismiss, for the banner of a turn the connection dropped in. */
internal class CutOffActions(val onSendAgain: () -> Unit = {}, val onDismiss: () -> Unit = {})

/** A queued message's Edit (with its new text), Remove and Send now; the not-sent banner's Send and Discard. */
internal class ExternalQueueActions(
    val edit: (id: String, text: String) -> Unit = { _, _ -> },
    val remove: (id: String) -> Unit = {},
    val sendNow: (id: String) -> Unit = {},
    val send: () -> Unit = {},
    val discard: () -> Unit = {},
)

/** Send again, or Discard (which gives the text back, for the box), for a message that didn't reach the agent. */
internal class UnsentActions(val onResend: () -> Unit = {}, val onDiscard: () -> String? = { null })

/**
 * What the chat's header and frame get from the app around it (docs/design/unified-agent-chats.md, "One frame"):
 * the lock, other chats waiting, the project's page, saving an export, and where to open (a search result).
 */
internal class ExternalChrome(
    /** The chat's title before the agent's session is open (the header needs the session). */
    val title: String = "",
    /** The chat's id, for its folder of shared copies in cache/exports (#713). */
    val chatId: String? = null,
    val lock: dev.locus.feature.chat.ChatMenuItem? = null,
    val mute: dev.locus.feature.chat.ChatMenuItem? = null,
    val waiting: dev.locus.feature.chat.WaitingBannerState? = null,
    val onOpenWaiting: (String) -> Unit = {},
    /** The screen-off time is used up (docs/design/stay-awake.md): said while the agent works. */
    val screenOff: dev.locus.feature.chat.ScreenOffState? = null,
    val onOpenProject: ((String) -> Unit)? = null,
    val onSaveExport: suspend (name: String, file: java.io.File) -> String = { name, _ -> name },
    /** The full text of an item shortened for storage, when its file is still on the phone, for Share (#677). */
    val fullText: suspend (dev.locus.core.data.acp.ExternalItem) -> java.io.File? = { null },
    /** Open at this transcript item (a search result) rather than at the end. */
    val focusMessageId: String? = null,
    /** Goes up each time the open chat is asked for that item. */
    val focusAsk: Int = 0,
    /** The menu's "Add to home screen", given the menu's close; null where it isn't offered. */
    val addToHome: (@androidx.compose.runtime.Composable (close: () -> Unit) -> Unit)? = null,
    /** The menu's "Continue on…" ([rememberContinueOn]); null while there's nothing to go on with. */
    val onContinueOn: (() -> Unit)? = null,
)

/** The chat's frame from the app around it: the lock, other chats waiting, the project, exports, where to open. */
@androidx.compose.runtime.Composable
internal fun rememberExternalChrome(
    chatId: String,
    title: String,
    viewModel: ExternalChatViewModel,
    onOpenChat: (String) -> Unit,
    onOpenProject: (String) -> Unit,
    focusMessageId: String?,
    focusAsk: Int,
    onContinueOn: (() -> Unit)?,
) = ExternalChrome(
    title = title, chatId = chatId,
    lock = dev.locus.feature.chat.rememberChatLockItem(chatId), mute = dev.locus.feature.chat.rememberChatMuteItem(chatId), addToHome = dev.locus.feature.chat.rememberAddToHome(chatId),
    waiting = dev.locus.feature.chat.rememberWaitingChats(chatId),
    onOpenWaiting = onOpenChat, screenOff = dev.locus.feature.chat.rememberScreenOff(chatId),
    onOpenProject = onOpenProject,
    onSaveExport = viewModel::saveExport, fullText = viewModel::fullTextOf,
    focusMessageId = focusMessageId, focusAsk = focusAsk, onContinueOn = onContinueOn,
)

/** The earlier sessions sheet's actions. */
internal class SessionsActions(
    val onShow: () -> Unit = {},
    val onMore: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onHide: () -> Unit = {},
    val onOpen: (dev.locus.core.data.acp.AcpSessionInfo) -> Unit = {},
    /** Deletes one (session/delete) after the user confirmed; offered only where the agent can. */
    val onDelete: (dev.locus.core.data.acp.AcpSessionInfo) -> Unit = {},
)

/** The chat's own sheets the dock's banners open: the sign-in sheet again, and the agent's output. */
internal class DockSheets(val onSignIn: () -> Unit = {}, val onOutput: () -> Unit = {})

/** Files that couldn't go to the agent: each name and why (too big, a credential, nowhere to put it). */
data class AttachNotice(val files: List<Pair<String, dev.locus.core.data.acp.AttachRefusal>>)

/** What the composer offers beyond text, from what the agent advertises; null or empty where it doesn't. */
internal class ComposerOffer(
    /** Pictures waiting to go with the next message. */
    val attachments: List<Part.Attachment> = emptyList(),
    /** Copies picked, shot or pasted pictures in; null when the agent takes no pictures (promptCapabilities.image). */
    val onAttach: ((List<Uri>) -> Deferred<Int>)? = null,
    val onRemoveAttachment: (Part.Attachment) -> Unit = {},
    /** The `@` list of the session folder's files; null where the files aren't on the phone. */
    val mentions: ComposerMentions? = null,
    /** Opens the sheet of one of the agent's options ([AcpConfigOption]) or, with null, its modes. */
    val onOption: (AcpConfigOption?) -> Unit = {},
    /** Turns a switch option on or off. */
    val onToggle: (AcpConfigOption, Boolean) -> Unit = { _, _ -> },
    /** The other agents for `/acp` and their words (after the agent's own commands); null where they aren't offered. */
    val switchTo: dev.locus.feature.chat.ComposerAgentSlash? = null,
    /** The user's saved prompts, for the `/` list and + → Insert a prompt; null where they aren't offered. */
    val prompts: dev.locus.feature.chat.ComposerPrompts? = null,
    /** Opens voice mode (the mic's long-press, the + sheet's Voice mode); null where speech recognition isn't available. */
    val onVoiceMode: (() -> Unit)? = null,
    /** Locus's `/context`: what the agent reported about its context; null where the agent has a `context` command of its own. */
    val onContext: (() -> Unit)? = null,
    /** Locus's `/usage`: Usage & limits with this agent first; null where the agent has both its words. */
    val usage: UsageCommand? = null,
    /** Passages quoted from the agent's replies, above the box (docs/design/quote-reply.md); null for none. */
    val quotes: dev.locus.feature.chat.ComposerQuotes? = null,
    /** Settings → Voice: how dictation listens. */
    val voice: dev.locus.core.model.VoiceSettings = dev.locus.core.model.VoiceSettings(),
    /** The box's text as the screen has it now, newer than the composer's until it's drawn again; null: nobody else sets it. */
    val currentText: (() -> String)? = null,
    /** Turns Auto on or off ([ExternalChatHeader.auto]); null where it isn't offered. */
    val onAuto: ((Boolean) -> Unit)? = null,
) {
    /** The + sheet has something of Locus's own to offer, whatever options the agent has. */
    val hasMore: Boolean get() = onAttach != null || offersWorking || prompts != null

    /** What the + sheet offers while the agent works: nothing that would change the turn under it. */
    val offersWorking: Boolean get() = onVoiceMode != null || onAuto != null

    /** The box holds something to send: [text], pictures or quotes. */
    fun fills(text: String): Boolean = text.isNotBlank() || attachments.isNotEmpty() || !quotes?.quotes.isNullOrEmpty()
}

/** What a tool row can do beyond showing itself: stop a terminal, open a file the call is about. */
internal class ExternalToolActions(
    /** Stops terminal [id] (the agent's command), as Stop does for Locus's own commands. */
    val onStopTerminal: (String) -> Unit = {},
    /** Opens a project file in Locus's code viewer at a line; null where the files aren't on the phone. */
    val onOpenFile: ((path: String, line: Int?) -> Unit)? = null,
)

/** What the transcript shows beyond the items: live terminals, the files the agent named or sent, and what a row can do. */
internal class TranscriptExtras(
    val files: Map<String, ExternalFileView> = emptyMap(),
    val tools: ExternalToolActions = ExternalToolActions(),
    /** The full text of items shortened for storage, by item key, while it's on the phone ([ShortenedNote]). */
    val fullTexts: Map<String, java.io.File> = emptyMap(),
    /** Said under a command the agent's own sandbox stopped ([sandboxNote]); null where it can run. */
    val sandboxNote: String? = null,
)

/** What the question card's buttons do: answer (accept, decline or cancel), and for a link, open it and say done. */
internal class ExternalQuestionActions(
    val onAnswer: (id: Long, answer: AcpElicitAnswer) -> Unit = { _, _ -> },
    /** An opened link's Done: the card goes. */
    val onDone: (id: Long) -> Unit = {},
    /** What's filled into each question, outliving the screen; null keeps it on the card only (previews, tests). */
    val forms: QuestionForms? = null,
)

/**
 * What's written live, as lambdas read only inside the parts that show it (the reply, a thought, a running tool, a
 * terminal), so a streamed chunk recomposes those alone. [probe]: told each time a row or live text is drawn (tests).
 */
@androidx.compose.runtime.Immutable
internal class LiveParts(
    val streamed: () -> String,
    val terminals: () -> Map<String, dev.locus.core.data.acp.ExternalTerminalView>,
    val steps: () -> ExternalLiveSteps = { ExternalLiveSteps() },
    val probe: ((String) -> Unit)? = null,
)

/** What the agent's rows need besides the rows themselves; the live parts in [live]. */
@androidx.compose.runtime.Immutable
internal class TranscriptParts(
    val agentName: String,
    val changeActions: ChangeActions,
    val extras: TranscriptExtras,
    val readAloud: dev.locus.feature.chat.ChatReadAloud,
    /** The links' context outside a reply (who the user named): a reply sets whether it read outside content. */
    val links: dev.locus.feature.chat.LinkContext,
    val live: LiveParts,
    /** When the turn that runs now began; null while none does. */
    val workingSince: Long? = null,
    /** The agent is ready and nothing above the composer asks or failed: the latest turn's result may take its colour. */
    val settled: Boolean = false,
    /** The model a reply is reported as ([externalModel]); the rows, for the message a reply answered. */
    val reportModel: String = agentName,
    val rows: List<ExternalRow> = emptyList(),
    /** The queued bubbles' buttons. */
    val queue: QueueRowActions = QueueRowActions(),
    /** Opens the chat a [HandoffLine] names. */
    val onOpenChat: (String) -> Unit = {},
    /** Quote and Quote reply in the agent's replies (docs/design/quote-reply.md); null where nothing can be quoted. */
    val quote: dev.locus.feature.chat.QuoteHandler? = null,
)
