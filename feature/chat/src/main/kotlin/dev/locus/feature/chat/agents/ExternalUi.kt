package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.ui.largeFont
import dev.locus.feature.chat.ChatHeader
import dev.locus.feature.chat.ChatItem
import dev.locus.feature.chat.ProjectChip
import dev.locus.feature.chat.R
import dev.locus.feature.chat.ShareChatButton
import dev.locus.feature.chat.WaitingChatsSlot

/**
 * The agent chat's own state on screen: which sheet is open, the sign-in sheet opening by itself when the agent
 * comes to need one, and the search result being brought into view ([focus], then washed: [flashKey]).
 */
@Stable
internal class ExternalUi(
    signInOpen: MutableState<Boolean>,
    outputOpen: MutableState<Boolean>,
    confirmDelete: MutableState<Boolean>,
    sheet: MutableState<String?>,
    focus: MutableState<String?>,
    flashKey: MutableState<String?>,
) {
    var signInOpen by signInOpen
    var outputOpen by outputOpen
    var confirmDelete by confirmDelete
    /** The agent's own sheets: [MODE_SHEET], [USAGE_SHEET], [CONTEXT_SHEET], [BRIEF_SHEET] or [OPTION_SHEET] and an option's id. */
    var sheet by sheet
    var focus by focus
    var flashKey by flashKey
}

@Composable
internal fun rememberExternalUi(state: ExternalChatState, header: ExternalChatHeader?, signInSheet: Boolean, initialOutput: Boolean, initialUsage: Boolean, focusMessageId: String?): ExternalUi {
    val needsSignIn = state.phase is ExternalPhase.SignIn
    // On a machine the sheet runs the agent's login there, so only a tap on the banner's Sign in opens it.
    val byItself = header != null && !header.signsInOnMachine
    val signInOpen = rememberSaveable { mutableStateOf(needsSignIn && byItself && signInSheet) }
    var neededBefore by rememberSaveable { mutableStateOf(needsSignIn && header != null) }
    // The sign-in sheet opens by itself when the agent comes to need one; closed, the banner's Sign in opens it again.
    if (header != null && needsSignIn != neededBefore) {
        neededBefore = needsSignIn
        signInOpen.value = needsSignIn && byItself
    }
    val outputOpen = rememberSaveable { mutableStateOf(initialOutput) }
    val confirmDelete = rememberSaveable { mutableStateOf(false) }
    val sheet = rememberSaveable { mutableStateOf(if (initialUsage) USAGE_SHEET else null) }
    // The agent advertised its own `context` (its `word` has no `/`) while Locus's sheet was open: close it.
    val ownContext = state.commands.any { it.word.equals(CONTEXT_SHEET, ignoreCase = true) }
    androidx.compose.runtime.LaunchedEffect(ownContext) { if (ownContext && sheet.value == CONTEXT_SHEET) sheet.value = null }
    // Opening at a search result: until it's been shown, the list stays where it was put.
    val focus = rememberSaveable { mutableStateOf(focusMessageId) }
    val flashKey = remember { mutableStateOf<String?>(null) }
    return remember { ExternalUi(signInOpen, outputOpen, confirmDelete, sheet, focus, flashKey) }
}

internal const val MODE_SHEET = "mode"
internal const val USAGE_SHEET = "usage"

/** `/context`: the usage sheet with a word on the missing split by part, or that the agent hasn't reported yet. */
internal const val CONTEXT_SHEET = "context"
internal const val OPTION_SHEET = "option:"

/** What the agent is told about where it runs ([AgentBriefSheet]). */
internal const val BRIEF_SHEET = "brief"

/**
 * The normal chat's header ([ChatHeader]): the title (the chat's own while the agent starts), under it the project
 * and who the agent is and where it runs; the context meter (under the title at a large font), the lock, Share, and
 * the agent's menu; other chats waiting under it.
 */
@Composable
internal fun ExternalTopBar(
    header: ExternalChatHeader?,
    state: ExternalChatState,
    chrome: ExternalChrome,
    ui: ExternalUi,
    hasPlan: Boolean,
    actions: ExternalChatActions,
    streaming: () -> String = { "" },
) {
    val meter = header != null && (state.transcript.usage != null || hasPlan)
    // The bar has one line under the title: at a large font who the agent is moves under the bar, where it wraps.
    val agentBelow = largeFont()
    ChatHeader(
        header?.title ?: chrome.title,
        onBack = actions.onBack,
        status = header?.let { h -> { HeaderStatus(h, chrome.onOpenProject, showAgent = !agentBelow) } },
        // At a large font the meter joins the agent's line under the bar (the bar's height is fixed).
        meters = if (meter && !agentBelow) ({ UsageButton(state, hasPlan) { ui.sheet = USAGE_SHEET } }) else null,
        actions = {
            if (header != null) {
                chrome.lockButton?.invoke()
                val items = remember(state.transcript.items) { exportItems(state.transcript.items) }
                // Nothing to share until the chat has a message.
                if (items.isNotEmpty()) {
                    val notKept = stringResource(R.string.chat_export_shortened)
                    // Shared during a turn, the reply being written goes too (its text is in the stream, not in [state]).
                    // Items shortened for storage go whole, from their files (#677), as All chats' export has them.
                    ShareChatButton(header.title, header.createdAt, items, chrome.onSaveExport, header.spec.name, chatId = chrome.chatId, itemsNow = {
                        val now = streaming()
                        fullExportItems(state.transcript.items, notKept, now, chrome.fullText)
                    })
                }
                ChatMenu(
                    state.connecting, actions.onReconnect, onSessions = actions.sessions.onShow.takeIf { state.agent?.listSessions == true },
                    addToHome = chrome.addToHome, onContinueOn = chrome.onContinueOn,
                    brief = MenuItem(stringResource(R.string.external_brief_title, header.spec.name)) { ui.sheet = BRIEF_SHEET }.takeIf { state.agent?.systemPrompt == true },
                ) { ui.confirmDelete = true }
            }
        },
        below = {
            if (header != null && agentBelow) {
                Row(Modifier.padding(start = Spacing.lg, end = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                    AgentLine(header, maxLines = Int.MAX_VALUE, modifier = Modifier.weight(1f))
                    if (meter) UsageButton(state, hasPlan) { ui.sheet = USAGE_SHEET }
                }
            }
            WaitingChatsSlot(chrome.waiting, chrome.onOpenWaiting, Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.xs))
        },
    )
}

/**
 * The one line under the title, as a Locus chat's: the project's chip (opens it), then the agent's logo and name, and
 * where it runs when there's no project ([showAgent]; at a large font the agent's line goes under the bar instead,
 * [AgentLine], where it wraps).
 */
@Composable
private fun HeaderStatus(header: ExternalChatHeader, onOpenProject: ((String) -> Unit)?, showAgent: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        val project = header.projectId
        // The agent's name never gives way. With a project its chip takes what's left (it says where the chat runs);
        // without one, where it runs does, cut short.
        val projectName = header.projectName
        val inProject = projectName != null && project != null
        if (projectName != null && project != null) {
            ProjectChip(projectName, onClick = { onOpenProject?.invoke(project) }, Modifier.weight(1f, fill = false).padding(end = Spacing.md))
        }
        if (showAgent) {
            AgentLogo(header.spec, size = IconSize.medium)
            SupportingText(header.spec.name, Modifier.padding(start = Spacing.xs), maxLines = 1)
            if (!inProject || header.awayFromLink) SupportingText(stringResource(R.string.external_header_where, whereLabel(header.where)), Modifier.weight(1f, fill = false), maxLines = 1)
        }
    }
}

/** The agent's logo, name and where it runs. */
@Composable
private fun AgentLine(header: ExternalChatHeader, maxLines: Int, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        AgentLogo(header.spec, size = IconSize.medium)
        SupportingText(stringResource(R.string.external_header, header.spec.name, whereLabel(header.where)), maxLines = maxLines)
    }
}

/** An entry of [ChatMenu] with words of its own. */
private class MenuItem(val label: String, val onClick: () -> Unit)

/** The top bar's menu: the agent's earlier sessions (when it lists them), Continue on…, what it's told, Reconnect, Add to home screen and Delete. */
@Composable
private fun ChatMenu(
    connecting: Boolean,
    onReconnect: () -> Unit,
    onSessions: (() -> Unit)?,
    /** The "Add to home screen" entry, given the menu's close; null where it isn't offered. */
    addToHome: (@Composable (close: () -> Unit) -> Unit)? = null,
    /** "Continue on…"; null while there's nothing to go on with. */
    onContinueOn: (() -> Unit)? = null,
    /** What the agent is told; null for one that takes no such text. */
    brief: MenuItem? = null,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) { Icon(LocusIcons.More, contentDescription = stringResource(R.string.external_more)) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            onSessions?.let { show ->
                DropdownMenuItem(text = { Text(stringResource(R.string.external_sessions_title)) }, onClick = { menu = false; show() })
            }
            onContinueOn?.let { go ->
                DropdownMenuItem(text = { Text(stringResource(R.string.continue_on_title)) }, onClick = { menu = false; go() })
            }
            brief?.let { item -> DropdownMenuItem(text = { Text(item.label) }, onClick = { menu = false; item.onClick() }) }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.external_reconnect)) },
                enabled = !connecting,
                onClick = { menu = false; onReconnect() },
            )
            addToHome?.invoke { menu = false }
            DropdownMenuItem(text = { Text(stringResource(R.string.external_delete)) }, onClick = { menu = false; onDelete() })
        }
    }
}

/**
 * The agent's transcript in the normal chat's export shapes (Share): the user's messages, the agent's replies and
 * narration (said by the agent, named in the export), and each tool call as a step line. Thoughts stay private.
 * Texts shortened for storage stay shortened here; a file made for the user goes through [fullExportItems].
 */
internal fun exportItems(items: List<ExternalItem>, streaming: String = ""): List<ChatItem> = items.mapNotNull { item ->
    when (item) {
        is ExternalItem.User -> ChatItem.User(item.key, item.text, item.attachments.map { it.asPart() })
        // The reply being written has its text in the stream ([streaming]), not in the screen's state.
        is ExternalItem.Agent -> item.text.ifEmpty { streaming.takeIf { item === items.last() }.orEmpty() }.takeIf { it.isNotBlank() }?.let { ChatItem.Assistant(item.key, it) }
        is ExternalItem.Tool -> item.call.title.takeIf { it.isNotBlank() }?.let { ChatItem.Note(item.key, it) }
        is ExternalItem.Thought, is ExternalItem.Notice, is ExternalItem.Handoff -> null
    }
}

/** The web hosts the user named in their messages: the agent's links to those open without asking, as in a Locus chat. */
internal fun userHosts(items: List<ExternalItem>): Set<String> =
    dev.locus.core.agent.Taint.hostsIn(items.filterIsInstance<ExternalItem.User>().map { it.text })

/**
 * Sends [text] with [send], except that a lone `/context` where Locus offers it ([onContext] not null) opens the sheet
 * instead, and one of [usage]'s words Usage & limits; neither is sent to the agent. True when the box is to be cleared.
 */
internal fun sendOrContext(text: String, onContext: (() -> Unit)?, usage: UsageCommand? = null, send: (String) -> Boolean): Boolean {
    val word = text.trim()
    val open = if (word == "/$CONTEXT_SHEET") onContext else usage?.takeIf { u -> u.words.any { word == "/$it" } }?.open
    if (open == null) return send(text)
    open()
    return true
}
