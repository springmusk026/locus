package dev.locus.feature.chat.agents

import android.net.Uri
import dev.locus.core.data.acp.AcpConfigOption
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.model.Part
import dev.locus.feature.chat.ChangeActions
import dev.locus.feature.chat.ComposerMentions
import kotlinx.coroutines.Deferred

/** What the chat can do; the route wires it to [ExternalChatViewModel]. */
internal class ExternalChatActions(
    val onBack: () -> Unit = {},
    val onSend: (String) -> Unit = {},
    val onStop: () -> Unit = {},
    val onAnswer: (Long, String?) -> Unit = { _, _ -> },
    val onMode: (String) -> Unit = {},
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
    /** The box's text changed (kept as the chat's draft). */
    val onDraftChange: (String) -> Unit = {},
    /** Gives a chat that was Locus's back to Locus while nothing was sent (docs/design/unified-agent-chats.md). */
    val onUnadopt: () -> Unit = {},
    /** A new chat with another agent ([agentId]) in the same project, with [draft] in its box (`/acp`, an agent's word). */
    val onSwitch: (agentId: String, draft: String) -> Unit = { _, _ -> },
    /** The message that didn't reach the agent ([dev.locus.core.data.acp.ExternalChatState.unsent]). */
    val unsent: UnsentActions = UnsentActions(),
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
    val lockButton: (@androidx.compose.runtime.Composable () -> Unit)? = null,
    val waiting: dev.locus.feature.chat.WaitingBannerState? = null,
    val onOpenWaiting: (String) -> Unit = {},
    val onOpenProject: ((String) -> Unit)? = null,
    val onSaveExport: suspend (name: String, file: java.io.File) -> String = { name, _ -> name },
    /** Open at this transcript item (a search result) rather than at the end. */
    val focusMessageId: String? = null,
)

/** The earlier sessions sheet's actions. */
internal class SessionsActions(
    val onShow: () -> Unit = {},
    val onMore: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onHide: () -> Unit = {},
    val onOpen: (dev.locus.core.data.acp.AcpSessionInfo) -> Unit = {},
)

/** The chat's own sheets the dock's banners open: the sign-in sheet again, and the agent's output. */
internal class DockSheets(val onSignIn: () -> Unit = {}, val onOutput: () -> Unit = {})

/** [this] for an agent that takes no pictures: the composer offers none. */
internal fun ExternalChatActions.withoutPictures(): ExternalChatActions = ExternalChatActions(
    onBack, onSend, onStop, onAnswer, onMode, onAuthenticate, onReconnect, onRetry, onDismissFailure, onTryAnyway, signIn, onInstall,
    onDismissInstall, onOpenTerminal, onOpenLinux, onDelete, changes, onOption, onAttach = null, onRemoveAttachment, onStopTerminal, onOpenFile, sessions,
    onRefreshQuota, onDraftChange, onUnadopt, onSwitch, unsent,
)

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
    /** Start dictating into the box on arrival (the Voice shortcut opened this chat), once. */
    val listenOnOpen: Boolean = false,
)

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
)

/**
 * What the agent's rows need besides the rows themselves. The live parts are lambdas ([streamed], [terminals]), read
 * only inside the reply and the terminal blocks that show them, so a streamed chunk recomposes those alone.
 */
@androidx.compose.runtime.Immutable
internal class TranscriptParts(
    val agentName: String,
    val changeActions: ChangeActions,
    val extras: TranscriptExtras,
    val readAloud: dev.locus.feature.chat.ReadAloud,
    /** The links' context outside a reply (who the user named): a reply sets whether it read outside content. */
    val links: dev.locus.feature.chat.LinkContext,
    val streamed: () -> String,
    val terminals: () -> Map<String, dev.locus.core.data.acp.ExternalTerminalView>,
)
