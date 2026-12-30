package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import dev.locus.core.data.acp.AgentAttachments
import dev.locus.core.data.acp.AgentBrief
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.AttachRefusal
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SuggestionRow
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.AgentPickerData
import dev.locus.feature.chat.AgentShortcuts
import dev.locus.feature.chat.ChatDockFrame
import dev.locus.feature.chat.ComposerAgentSlash
import dev.locus.feature.chat.R
import dev.locus.feature.chat.TranscriptFollower

/**
 * The bottom, in the frame every chat shares ([ChatDockFrame]: above the keyboard, jump to latest, the cards capped
 * to a share of the screen): a message that didn't go, what stands in the way (starting, signing in, a problem), the
 * agent's questions, then the composer.
 */
@Composable
internal fun ExternalDock(
    header: ExternalChatHeader,
    state: ExternalChatState,
    actions: ExternalChatActions,
    dock: DockParts,
    follower: TranscriptFollower?,
    onJumpToLatest: () -> Unit,
    onSend: () -> Unit,
) {
    ChatDockFrame(
        follower,
        onJumpToLatest,
        // While the agent asks, answering matters more than the transcript: its card gets more of the height.
        waiting = state.permissions.isNotEmpty() || state.questions.isNotEmpty(),
        cards = {
            // First, so Stop shows without scrolling at a large font too.
            dock.sendingFile?.let { SendingFileLine(it, actions.onStopSending) }
            UnsentBanner(header, state, actions.unsent, onRestore = { t -> dock.onTextChange(restoredDraft(dock.text, t)) })
            dock.edit?.let { edit ->
                QueueAnnouncer(state, header.spec.name, edit, dock.text, dock.onTextChange)
                QueueNotSentBanner(state, actions.queue, onDiscard = { if (edit.editing != null) edit.end(dock.onTextChange) })
                EditingQueuedBanner(edit, onStop = { edit.end(dock.onTextChange) })
            }
            dock.attachNotice?.let { AttachNoticeBanner(header.spec.name, it, actions.onDismissAttachNotice) }
            PhaseBanner(header, state, actions, dock.sheets)
            state.questions.forEach { q -> ExternalQuestionCard(q, header.spec.name, actions.questions) }
        },
        // One at a time, the oldest first; the card says how many come after it.
        request = state.permissions.firstOrNull()?.let { p ->
            { PermissionCard(p, header.spec.name, pinned = true, after = state.permissions.size - 1, onAnswer = actions.onAnswer) }
        },
        composer = {
            ExternalComposer(
                text = dock.text,
                onTextChange = dock.onTextChange,
                state = state,
                header = header,
                onSend = onSend,
                onStop = actions.onStop,
                offer = dock.offer,
            )
        },
    )
}

/**
 * The message that didn't reach the agent (it didn't start, or Stop while it started), as the normal chat's unsent
 * messages: Send sends it again (starting the agent), Discard drops it and puts its text back in the box
 * ([restoredDraft]).
 */
@Composable
private fun UnsentBanner(header: ExternalChatHeader, state: ExternalChatState, actions: UnsentActions, onRestore: (String) -> Unit) {
    if (state.unsent == null || state.connecting || state.queued != null) return
    Banner(
        stringResource(R.string.external_unsent, header.spec.name),
        Tone.Brand,
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        actionsBelow = true,
    ) {
        TextButton(onClick = { actions.onDiscard()?.let(onRestore) }) { Text(stringResource(R.string.chat_screen_discard)) }
        TextButton(onClick = actions.onResend) { Text(stringResource(R.string.chat_screen_send)) }
    }
}

/** The box after Discard gives back [discarded]: after what's typed there already, never instead of it. */
internal fun restoredDraft(box: String, discarded: String): String = when {
    discarded.isEmpty() -> box
    box.isBlank() -> discarded
    else -> box.trimEnd() + "\n\n" + discarded
}

/** Files that couldn't go to the agent, each kind of reason in a line of its own, until closed. */
@Composable
private fun AttachNoticeBanner(agentName: String, notice: AttachNotice, onDismiss: () -> Unit) {
    val lines = notice.files.groupBy({ it.second }, { it.first }).map { (why, names) ->
        val list = names.joinToString(", ")
        when (why) {
            AttachRefusal.TOO_BIG -> stringResource(R.string.external_attach_too_big, list, agentName, AgentAttachments.MAX_BYTES / BYTES_PER_MB)
            AttachRefusal.SECRET -> stringResource(R.string.external_attach_secret, list, agentName)
            AttachRefusal.KEYS_CLOSED -> stringResource(R.string.external_attach_keys_closed, list, agentName)
            AttachRefusal.NO_SPACE -> stringResource(R.string.external_attach_no_space, list, agentName)
            AttachRefusal.NO_ROUTE -> stringResource(R.string.external_attach_no_route, list, agentName)
        }
    }
    Banner(
        lines.joinToString("\n"),
        Tone.Caution,
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        title = stringResource(R.string.external_attach_title),
        onDismiss = onDismiss,
    )
}

private const val BYTES_PER_MB = 1024 * 1024

/** Deleting the chat: asked first. */
@Composable
internal fun DeleteSheet(agentName: String, onDelete: () -> Unit, onDismiss: () -> Unit) {
    ConfirmSheet(
        title = stringResource(R.string.external_delete_title),
        message = stringResource(R.string.external_delete_body, agentName),
        confirmLabel = stringResource(R.string.external_delete),
        onConfirm = onDelete,
        onDismiss = onDismiss,
        tone = Tone.Critical,
    )
}

/** The agent's option, mode, usage, brief and earlier-sessions sheets; [sheet] names the open one of the first three. */
@Composable
internal fun AgentSheets(header: ExternalChatHeader, state: ExternalChatState, actions: ExternalChatActions, sessions: SessionsUi?, sheet: String?, plan: UsagePlan, brief: AgentBrief?, close: () -> Unit) {
    SheetFor(sheet?.let { OpenAgentSheet(it, state, plan, brief) }) { AgentSheet(it, header, actions, close) }
    SheetFor(sessions?.let { it to (state.agent?.deleteSession == true) }) { (sessions, canDelete) ->
        SessionsSheet(
            header.spec.name, sessions,
            onOpen = actions.sessions.onOpen, onMore = actions.sessions.onMore, onRetry = actions.sessions.onRetry, onDismiss = actions.sessions.onHide,
            onDelete = actions.sessions.onDelete.takeIf { canDelete },
        )
    }
}

/** The open [sheet] with what it shows, which it keeps while it slides away. */
private data class OpenAgentSheet(val sheet: String, val state: ExternalChatState, val plan: UsagePlan, val brief: AgentBrief?)

@Composable
private fun AgentSheet(open: OpenAgentSheet, header: ExternalChatHeader, actions: ExternalChatActions, close: () -> Unit) {
    val (sheet, state, plan) = open
    val option = sheet.removePrefix(OPTION_SHEET).takeIf { sheet.startsWith(OPTION_SHEET) }?.let { id -> state.options.firstOrNull { it.id == id } }
    val usage = state.transcript.usage
    val modes = state.modePicker
    when {
        option != null -> OptionSheet(option, onPick = { close(); actions.onOption(option.id, it) }, onDismiss = close, note = modesNote(header, state, option))
        (sheet == USAGE_SHEET || sheet == CONTEXT_SHEET) && (usage != null || plan.view != null) -> UsageSheet(
            header.spec.name, usage, onDismiss = close,
            plan = plan,
            onRefreshQuota = actions.onRefreshQuota,
            onTerminal = { command -> close(); actions.onOpenTerminal(command) },
            // `/context`: what the agent reports is all there is; Locus doesn't build its requests.
            noSplit = sheet == CONTEXT_SHEET,
            limits = header.usageTarget,
        )
        sheet == BRIEF_SHEET -> AgentBriefSheet(header.spec.name, open.brief, state.briefRefused, actions.brief, onDismiss = close)
        sheet == CONTEXT_SHEET -> NoUsageSheet(header.spec.name, onDismiss = close)
        sheet == MODE_SHEET && modes != null -> ExternalModeSheet(modes, onPick = { close(); actions.onMode(it) }, onDismiss = close)
    }
}

/**
 * A new chat: who it's with, where, and the one thing to know about its tools; then the agent's own `/` commands
 * as starters (a tap puts one in the box), as a Locus chat offers its suggestions.
 */
@Composable
internal fun EmptyChat(
    header: ExternalChatHeader,
    modifier: Modifier = Modifier,
    onUnadopt: (() -> Unit)? = null,
    commands: List<String> = emptyList(),
    onPick: (String) -> Unit = {},
) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(Spacing.xxl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AgentLogo(header.spec, size = IconSize.hero)
        Text(
            stringResource(R.string.external_empty_title, header.spec.name),
            Modifier.padding(top = Spacing.lg),
            style = LocusType.stateTitle,
            textAlign = TextAlign.Center,
        )
        SupportingText(
            stringResource(R.string.external_empty_where, whereLabel(header.where), header.where.cwd),
            Modifier.padding(top = Spacing.sm).widthIn(max = Sizes.readable),
            style = LocusType.rowSupporting,
            textAlign = TextAlign.Center,
        )
        SupportingText(
            stringResource(R.string.external_empty_tools, header.spec.name),
            Modifier.padding(top = Spacing.md).widthIn(max = Sizes.readable),
            textAlign = TextAlign.Center,
        )
        if (commands.isNotEmpty()) {
            SuggestionRow(commands.take(STARTERS).map { "/$it" }, onPick = { onPick("$it ") }, Modifier.padding(top = Spacing.lg))
        }
        // Turned into the agent's chat from an empty Locus chat: until something is sent, it can go back.
        if (onUnadopt != null) {
            OutlinedButton(onClick = onUnadopt, modifier = Modifier.padding(top = Spacing.lg)) {
                Text(stringResource(R.string.agents_unadopt))
            }
        }
    }
}

/** How many of the agent's commands a new chat offers as starters. */
private const val STARTERS = 6

/**
 * The other agents for this chat's `/` list (docs/design/unified-agent-chats.md, "Slash commands"): `/acp` and their
 * words, after the agent's own commands, which win when a word is both. A pick starts a new chat with that agent
 * where this one runs, the text after the word in its box.
 */
@Composable
internal fun rememberAgentSwitch(
    header: ExternalChatHeader,
    state: ExternalChatState,
    others: List<AgentRow>,
    onTextChange: (String) -> Unit,
    onSwitch: (String, String) -> Unit,
): ComposerAgentSlash? {
    if (others.isEmpty()) return null
    val own = remember(state.commands) { state.commands.map { it.word.lowercase() }.toSet() }
    val specs = others.map { it.spec }
    val shortcuts = remember(specs, own) {
        AgentShortcuts.of(specs, own).mapNotNull { s ->
            val free = s.words.filter { it !in own }
            free.firstOrNull()?.let { s.copy(word = it, aliases = free.drop(1)) }
        }
    }
    // On a computer, the new chat runs there too; on the phone, only agents that run on the phone can.
    val where = remember(header.where) {
        (header.where as? ExternalWhere.Ssh)?.let { AgentWhere(listOf(AgentMachine(it.hostId, it.hostLabel)), fixed = AgentPlace(it.hostId, it.cwd)) } ?: AgentWhere()
    }
    val switch by rememberUpdatedState(onSwitch)
    return remember(shortcuts, others, where) {
        ComposerAgentSlash(
            shortcuts,
            AgentPickerData(agents = others, where = where),
            temporary = false,
            onPick = { id, draft -> onTextChange(draft); switch(id, draft) },
            onAcp = { onTextChange("/acp ") },
        )
    }
}
