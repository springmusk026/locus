package dev.locus.feature.chat.agents

import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import dev.locus.core.agent.prompt.SlashQuery
import dev.locus.core.data.acp.AcpCommand
import dev.locus.core.data.acp.AcpConfigOption
import dev.locus.core.data.acp.AcpPlanEntry
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.designsystem.ChatGlyphs
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.floatingSurface
import dev.locus.core.model.TodoItem
import dev.locus.core.model.TodoStatus
import dev.locus.feature.chat.BarButton
import dev.locus.feature.chat.BarPill
import dev.locus.feature.chat.ChecklistStrip
import dev.locus.feature.chat.ComposerActions
import dev.locus.feature.chat.ComposerFieldRow
import dev.locus.feature.chat.ComposerFlags
import dev.locus.feature.chat.ComposerMentionList
import dev.locus.feature.chat.ComposerMic
import dev.locus.feature.chat.ComposerPending
import dev.locus.feature.chat.ComposerPlaceholder
import dev.locus.feature.chat.ComposerPrompts
import dev.locus.feature.chat.ComposerSendAction
import dev.locus.feature.chat.ComposerSendActions
import dev.locus.feature.chat.ComposerSuggestionList
import dev.locus.feature.chat.ComposerTextSync
import dev.locus.feature.chat.DictationBox
import dev.locus.feature.chat.DictationStrip
import dev.locus.feature.chat.InsertPrompt
import dev.locus.feature.chat.NoSavedPromptsRow
import dev.locus.feature.chat.R
import dev.locus.feature.chat.SavedPromptRows
import dev.locus.feature.chat.SlashCommand
import dev.locus.feature.chat.description
import dev.locus.feature.chat.icon
import dev.locus.feature.chat.rememberComposerAttach
import dev.locus.feature.chat.rememberComposerDictation
import dev.locus.feature.chat.rememberComposerTextState
import dev.locus.feature.chat.rememberDictatedSend
import dev.locus.feature.chat.rememberMention
import dev.locus.feature.chat.slashPrompts
import kotlinx.coroutines.CompletableDeferred
import java.util.Locale

/**
 * The normal chat's bar ([dev.locus.feature.chat.LocusComposer]'s pieces) for an agent: the plan docked on
 * top, pictures waiting to go, the agent's `/` commands and the `@` list over the box, then `+`, the mode,
 * the model, the thinking level and any switch that's on, and Send, the mic or Stop.
 */
@Composable
internal fun ExternalComposer(
    text: String,
    onTextChange: (String) -> Unit,
    state: ExternalChatState,
    header: ExternalChatHeader,
    onSend: () -> Unit,
    onStop: () -> Unit,
    offer: ComposerOffer = ComposerOffer(),
) {
    val enabled = state.typeable
    // While the agent works a message still goes: it waits in the queue for the turn to end.
    val attach = rememberComposerAttach(offer.onAttach ?: { CompletableDeferred(0) })
    val sync = remember { ComposerTextSync() }
    val box = rememberComposerTextState(text, sync, onTextChange)
    val dictation = rememberComposerDictation(DictationBox(box, sync, offer.currentText, onTextChange), offer.listenInAppLanguage)
    val flags = dev.locus.feature.chat.agentComposerFlags(
        enabled, state.busy, filled = offer.fills(text.ifBlank { dictation.partial }), attach.importing > 0, dictation.available, dictation.listening,
    )
    val focus = remember { FocusRequester() }
    val acceptPictures: (List<Uri>) -> Unit = if (offer.onAttach != null) attach else { _ -> }
    val send = rememberDictatedSend(dictation, onSend)
    InsertPrompt(offer.prompts, text, onTextChange, focus)
    var more by rememberSaveable { mutableStateOf(false) }
    val slash = if (enabled) SlashQuery.of(text) else null
    val mention = rememberMention(TextFieldValue(box.text.toString(), box.selection), offer.mentions, offered = enabled && slash == null)
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm).floatingSurface()) {
        PlanStrip(state)
        ComposerPending(offer.attachments, picked = null, ComposerActions(onRemoveAttachment = offer.onRemoveAttachment), importing = attach.importing, onCancelImport = attach.cancel)
        dev.locus.feature.chat.ComposerQuoteCards(offer.quotes, focus)
        val switch = offer.switchTo?.takeIf { enabled }
        val acpFree = state.commands.none { it.word.equals(dev.locus.feature.chat.AgentShortcuts.ACP, ignoreCase = true) }
        val switchMatch = switch?.let { sw ->
            remember(text, sw.shortcuts, acpFree) {
                dev.locus.feature.chat.AgentShortcuts.match(text, sw.shortcuts, sw.data.agents.associate { it.spec.id to it.spec.name }, acpLists = true, acpFree = acpFree)
            }
        }
        val context = offer.onContext?.let { open -> { onTextChange(""); open() } }
        val usage = offer.usage?.let { u -> UsageCommand(u.words) { onTextChange(""); u.open() } }
        AgentCommands(state.commands, slash, switchMatch?.let { m -> switch?.let { m to it } }, context, usage, offer.prompts) { c -> onTextChange("/${c.word} ") }
        ComposerMentionList(mention, offer.mentions, text, box, onTextChange)
        DictationStrip(dictation.state, dictation.actions)
        ComposerFieldRow(
            text, flags,
            // While the agent works the box takes text: say that what's sent now goes when it's done.
            ComposerPlaceholder(stringResource(state.placeholder, header.spec.name), planMode = false),
            send, focus, panels = emptyList(), state = box, attach = acceptPictures,
        )
        val buttons = ComposerSendActions(onSend = send, onStop = onStop, onListen = dictation.start, onVoiceMode = offer.onVoiceMode, onListenStop = dictation.actions.onStop)
        ComposerButtons(state, header, offer, enabled, onMore = { more = true }) {
            // Stop while the box is empty; with text, Send (it queues while the agent works).
            if (flags.micBesideSend) ComposerMic(listening = false, buttons)
            ComposerSendAction(sendFlags(flags, state), buttons)
        }
    }
    if (more) MoreSheet(state, offer, acceptPictures, onPrompts = offer.prompts?.let { p -> { p.open(text) } }) { more = false }
}

/** The + sheet; while the agent works only Voice mode is offered: the rest would change the turn under it. */
@Composable
private fun MoreSheet(state: ExternalChatState, offer: ComposerOffer, onAttach: (List<Uri>) -> Unit, onPrompts: (() -> Unit)?, onClose: () -> Unit) {
    val working = state.working
    ExternalMoreSheet(
        options = if (working) emptyList() else state.options.filter { it.inMoreSheet },
        pictures = offer.onAttach != null && !working,
        onAttach = onAttach,
        onOption = { onClose(); offer.onOption(it) },
        onToggle = offer.onToggle,
        onDismiss = onClose,
        onVoiceMode = offer.onVoiceMode?.let { open -> { onClose(); open() } },
        // As in a Locus chat, whose + is off while it works; `/` offers them then too.
        onPrompts = onPrompts?.takeIf { !working }?.let { open -> { onClose(); open() } },
    )
}

/**
 * Something runs that Send would overtake: a turn, or a message waiting to go (Stop takes it back). The agent starting
 * isn't: a message written meanwhile waits for it and goes once it's ready. A message waiting for a sign-in isn't
 * running either: the banner above says what to do, not Stop.
 */
internal val ExternalChatState.busy: Boolean
    get() = working || (queued != null && phase !is ExternalPhase.SignIn)

/** The box takes text: not while signing in, nor with an agent of another protocol version. */
private val ExternalChatState.typeable: Boolean
    get() = phase.let { p -> p !is ExternalPhase.SignIn && !(p is ExternalPhase.Offline && p.problem is ExternalProblem.Version) }

/** The agent's plan, docked on top of the composer as the normal chat's checklist. */
@Composable
private fun PlanStrip(state: ExternalChatState) {
    val plan = state.transcript.plan
    if (!plan.isNullOrEmpty()) {
        ChecklistStrip(plan.map(AcpPlanEntry::toTodo), running = state.working)
        GroupDivider(inset = Spacing.lg)
    }
}

/** The bar under the box: +, the agent's option pills (scrolling when they don't fit), then [send]. */
@Composable
private fun ComposerButtons(state: ExternalChatState, header: ExternalChatHeader, offer: ComposerOffer, enabled: Boolean, onMore: () -> Unit, send: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = Spacing.xs, end = Spacing.sm, bottom = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            val controls = enabled && !state.connecting
            val voice = offer.onVoiceMode != null
            if (offer.hasMore || state.options.any { it.inMoreSheet }) {
                // While the agent works it still opens, for Voice mode alone.
                BarButton(LocusIcons.Add, stringResource(R.string.chat_composer_more), enabled = controls && (!state.working || voice), onClick = onMore)
            }
            OptionPills(state, header, controls, offer)
        }
        Row(Modifier.padding(start = Spacing.xs)) { send() }
    }
}

/** Options shown in the bar itself: the mode, the model and the thinking level; switches when on. Others are in the + sheet. */
private val AcpConfigOption.inBar: Boolean get() = !boolean && category in BAR_CATEGORIES

private val AcpConfigOption.inMoreSheet: Boolean get() = !inBar

private val BAR_CATEGORIES = setOf(AcpConfigOption.MODE, AcpConfigOption.MODEL, AcpConfigOption.THOUGHT_LEVEL)

/** The mode (an option, or the agent's modes), the model with the agent's logo, the thinking level, and each switch that's on. */
@Composable
private fun OptionPills(state: ExternalChatState, header: ExternalChatHeader, enabled: Boolean, offer: ComposerOffer) {
    val options = state.options
    options.firstOrNull { it.category == AcpConfigOption.MODE && !it.boolean }?.let { o ->
        OptionPill(o, LocusIcons.Layers, enabled, offer)
    } ?: state.modePicker?.let { modes ->
        val name = modes.available.firstOrNull { it.id == modes.current }?.name ?: modes.current
        BarPill(
            label = name,
            active = false,
            enabled = enabled,
            description = stringResource(R.string.external_mode_description, name),
            onClickLabel = stringResource(R.string.external_mode_change),
            onClick = { offer.onOption(null) },
            icon = LocusIcons.Layers,
        )
    }
    options.firstOrNull { it.category == AcpConfigOption.MODEL && !it.boolean }?.let { o ->
        val name = o.currentName
        BarPill(
            label = name,
            active = false,
            enabled = enabled,
            description = stringResource(R.string.chat_composer_model, name),
            onClickLabel = stringResource(R.string.chat_composer_model_change),
            onClick = { offer.onOption(o) },
            leading = { AgentLogo(header.spec, size = IconSize.medium) },
        )
    }
    options.firstOrNull { it.category == AcpConfigOption.THOUGHT_LEVEL && !it.boolean }?.let { o -> OptionPill(o, ChatGlyphs.Thought, enabled, offer) }
    options.filter { it.boolean && it.on }.forEach { o ->
        BarPill(
            label = o.name,
            active = true,
            enabled = enabled,
            description = o.name,
            state = stringResource(R.string.chat_composer_on),
            onClickLabel = stringResource(R.string.external_option_turn_off, o.name),
            onClick = { offer.onToggle(o, false) },
        )
    }
}

@Composable
private fun OptionPill(option: AcpConfigOption, icon: ImageVector, enabled: Boolean, offer: ComposerOffer) {
    val name = option.currentName
    BarPill(
        label = name,
        active = false,
        enabled = enabled,
        description = stringResource(R.string.external_option_description, option.name, name),
        onClickLabel = stringResource(R.string.external_option_change, option.name),
        onClick = { offer.onOption(option) },
        icon = icon,
    )
}

/**
 * The agent's `/` commands matching what's typed ([query], null when the box isn't a `/` word), in the `/` list's
 * look, a pick putting `/name ` in the box; then Locus's `/context` ([onContext], null where the agent has its own)
 * and `/usage` ([usage], under the word the agent leaves free), which act at once; then the user's saved [prompts] under
 * their own heading, a pick filling the box without sending; then the other agents ([switch]: `/acp`, their words) under "Switch to".
 */
@Composable
private fun AgentCommands(
    commands: List<AcpCommand>,
    query: String?,
    switch: Pair<dev.locus.feature.chat.AgentSlashMatch, dev.locus.feature.chat.ComposerAgentSlash>?,
    onContext: (() -> Unit)?,
    usage: UsageCommand?,
    prompts: ComposerPrompts?,
    onPick: (AcpCommand) -> Unit,
) {
    val matches = remember(commands, query) { query?.let { agentCommandMatches(commands, it) }.orEmpty() }
    val context = onContext?.takeIf { query != null && CONTEXT_SHEET.startsWith(query.lowercase()) }
    // Listed for either word, so `/usage` still finds the page (as `/limits`) under an agent's own `/usage`.
    val limits = usage?.takeIf { query != null && freeUsageWords(emptyList()).any { w -> w.startsWith(query.lowercase()) } }
    val saved = remember(prompts?.list, commands, query) { query?.let { q -> slashPrompts(prompts?.list.orEmpty(), q, commands.map { it.word.lowercase(Locale.ROOT) }.toSet()) }.orEmpty() }
    val none = prompts?.takeIf { it.list.isEmpty() && query?.isEmpty() == true }
    if (matches.isEmpty() && saved.isEmpty() && listOfNotNull(switch, context, limits, none).isEmpty()) return
    ComposerSuggestionList(AGENT_SLASH_TAG) {
        matches.forEach { c ->
            ListRow(
                title = c.slashed,
                subtitle = listOfNotNull(c.description?.takeIf { it.isNotBlank() }, c.hint?.let { stringResource(R.string.external_command_hint, it) }).joinToString(" · ").ifEmpty { null },
                subtitleMaxLines = 2,
                onClick = { onPick(c) },
                leading = { IconTile(LocusIcons.Prompt) },
            )
        }
        if (context != null) LocusCommandRow(CONTEXT_SHEET, SlashCommand.CONTEXT, stringResource(R.string.chat_command_context_external), context)
        if (limits != null) LocusCommandRow(limits.words.first(), SlashCommand.USAGE, stringResource(SlashCommand.USAGE.description()), limits.open)
        if (saved.isNotEmpty()) {
            SectionLabel(stringResource(R.string.chat_composer_slash_none_title))
            // The box holds only the `/` search, which the prompt replaces.
            SavedPromptRows(saved) { p -> prompts?.pick(p, SLASH + query.orEmpty(), true) }
        }
        if (none != null) NoSavedPromptsRow { none.open("") }
        if (switch != null) {
            SectionLabel(stringResource(R.string.agents_switch_to))
            dev.locus.feature.chat.AgentSlashRows(switch.first, switch.second)
        }
    }
}

/** One of Locus's own commands in the agent's list, as `/`[word], with the icon a Locus chat gives it. */
@Composable
private fun LocusCommandRow(word: String, command: SlashCommand, description: String, onClick: () -> Unit) = ListRow(
    title = stringResource(R.string.chat_command_title, word),
    subtitle = description,
    subtitleMaxLines = 2,
    onClick = onClick,
    leading = { IconTile(command.icon()) },
)

/** The agent's commands whose name starts with [query] (case ignored), then those that only contain it. */
internal fun agentCommandMatches(commands: List<AcpCommand>, query: String): List<AcpCommand> {
    val q = query.lowercase()
    val starts = commands.filter { it.word.lowercase().startsWith(q) }
    val contains = commands.filter { it !in starts && q.isNotEmpty() && q in it.word.lowercase() }
    return (starts + contains).distinctBy { it.word }
}

/** The agent's `/` list, for tests. */
internal const val AGENT_SLASH_TAG = "composer-agent-slash"

private fun AcpPlanEntry.toTodo() = TodoItem(content, TodoStatus.parse(status) ?: TodoStatus.PENDING)

/** The command as typed: `/` and its name (not text to translate). */
private val AcpCommand.slashed: String get() = SLASH + word

private const val SLASH = "/"

/** The box's hint: who it's for, or, while the agent works, that what's sent now goes when it's done. */
/** Send while there's text (it queues while the agent works), else Stop while something runs; nothing while it stops. */
private fun sendFlags(flags: ComposerFlags, state: ExternalChatState): ComposerFlags {
    val stopping = (state.phase as? ExternalPhase.Working)?.stopping == true
    return flags.copy(running = state.busy && !flags.canSend, enabled = flags.enabled && (!stopping || flags.canSend))
}

private val ExternalChatState.placeholder: Int
    get() = if (working) R.string.external_composer_busy else R.string.external_composer_placeholder
