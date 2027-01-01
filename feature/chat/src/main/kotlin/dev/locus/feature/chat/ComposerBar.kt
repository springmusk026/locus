package dev.locus.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import dev.locus.core.designsystem.ChatGlyphs
import dev.locus.core.designsystem.ComposerSizes
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.labelRes
import dev.locus.core.designsystem.tabMovesFocus
import dev.locus.core.model.ChatMode
import dev.locus.core.model.Part

/**
 * What waits to go with the message, above the text box: a spinner chip for the files still being copied in
 * ([importing]), which [onCancelImport] drops, the element picked in the browser, then the attachments.
 */
@Composable
internal fun ComposerPending(attachments: List<Part.Attachment>, picked: String?, actions: ComposerActions, importing: Int = 0, onCancelImport: () -> Unit = {}) {
    if (attachments.isNotEmpty() || picked != null || importing > 0) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(start = Spacing.md, end = Spacing.md, top = Spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            // First, so its cancel is in view however many files wait after it.
            if (importing > 0) ComposerImporting(importing, onCancelImport)
            picked?.let { ComposerPick(it, onRemove = actions.onRemovePick) }
            attachments.forEach { a -> ComposerAttachment(a, onRemove = { actions.onRemoveAttachment(a) }) }
        }
    }
}

/**
 * The `/` list ([SlashSuggestions]) while the box holds a `/` query ([slash]) and saved prompts are offered,
 * with the built-in [commands] where the chat has them.
 */
@Composable
internal fun ComposerSlash(
    slash: String?,
    prompts: ComposerPrompts?,
    text: String,
    onTextChange: (String) -> Unit,
    showBtw: Boolean,
    commands: ComposerCommands? = null,
    onCommand: (SlashCommand) -> Unit = {},
    /** What's typed picks coding agents (`/codex`, `/acp …`), and what a pick does; null for none. */
    agents: Pair<AgentSlashMatch, ComposerAgentSlash>? = null,
) {
    if (slash != null && prompts != null) {
        SlashSuggestions(
            query = slash,
            prompts = prompts.list,
            showBtw = showBtw,
            onPick = { p -> prompts.pick(p, text, true) },
            onBtw = { onTextChange("/btw ") },
            onOpenPicker = { prompts.open(text) },
            commands = commands?.available.orEmpty(),
            onCommand = onCommand,
            agents = agents,
        )
    } else if (agents != null) {
        // `/codex fix the build`, `/acp cl`: only the agents, the text after the word kept for their chat.
        ComposerSuggestionList(SLASH_TAG) { AgentSlashRows(agents.first, agents.second) }
    }
}

/**
 * The text box, with the panel toggles beside it so it never runs under them. They give way while there
 * is text (the field needs the room) and come back once it's empty.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ComposerFieldRow(
    text: String,
    flags: ComposerFlags,
    placeholder: ComposerPlaceholder,
    onSend: () -> Unit,
    focus: FocusRequester,
    panels: List<ComposerPanel>,
    /** The box's text and cursor ([rememberComposerTextState]), hoisted so the `@` list can read the cursor and put a path at it. */
    state: TextFieldState,
    /** Attaches files ([rememberComposerAttach]): pictures pasted, inserted from the keyboard or dropped go there ([rememberComposerPaste]). */
    attach: (List<android.net.Uri>) -> Unit,
) {
    // Like picked ones; not while the + sheet is off.
    val paste = rememberComposerPaste(attach, canAttach = flags.controlsEnabled)
    Row(verticalAlignment = Alignment.Top) {
        // The TextFieldState overload: only it receives content from the keyboard and the clipboard
        // (developer.android.com/reference/kotlin/androidx/compose/foundation/content/contentReceiver.modifier).
        BasicTextField(
            state = state,
            enabled = flags.enabled,
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = MAX_LINES),
            textStyle = LocusType.body.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = if (flags.imeSend) KeyboardOptions(imeAction = ImeAction.Send) else KeyboardOptions.Default,
            onKeyboardAction = if (flags.imeSend) KeyboardActionHandler { if (flags.canSend) onSend() } else null,
            // The tag lets instrumentation tests type into the composer (app/src/androidTest).
            // The padding sits inside the decorator, so a tap anywhere in the box's height lands in the field.
            modifier = Modifier.weight(1f).heightIn(min = ComposerSizes.field).testTag(COMPOSER_TAG)
                .focusRequester(focus).contentReceiver(paste)
                // A hardware keyboard's Ctrl+Enter is the send button; plain Enter keeps doing what it does above.
                .sendOnCtrlEnter(canSend = { flags.canSend }, onSend = onSend).tabMovesFocus(),
            decorator = { inner ->
                Box(Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.md, bottom = Spacing.xs)) {
                    if (state.text.isEmpty()) {
                        SupportingText(
                            composerPlaceholder(LocalResources.current, flags.asking, flags.answering, flags.running, placeholder.planMode, idle = placeholder.idle),
                            style = LocusType.rowTitle,
                        )
                    }
                    inner()
                }
            },
        )
        AnimatedVisibility(
            visible = panels.isNotEmpty() && text.isEmpty(),
            enter = fadeIn() + expandHorizontally(expandFrom = Alignment.Start),
            exit = fadeOut() + shrinkHorizontally(shrinkTowards = Alignment.Start),
        ) {
            Row(Modifier.padding(end = Spacing.sm)) {
                panels.forEach { p ->
                    BarButton(p.icon, p.label, onClick = p.onToggle, active = p.open, state = stringResource(if (p.open) R.string.chat_composer_panel_open else R.string.chat_composer_panel_closed), live = p.live)
                }
            }
        }
    }
}

/** What the empty box says when nothing else applies ([composerPlaceholder]): the caller's text, or plan mode's. */
internal class ComposerPlaceholder(val idle: String, val planMode: Boolean)

/** What the bar's right end does: send, stop the task, or dictate ([onListen], and [onListenStop] while it listens). */
internal class ComposerSendActions(
    val onSend: () -> Unit,
    val onStop: () -> Unit,
    val onListen: () -> Unit,
    val onVoiceMode: (() -> Unit)?,
    val onListenStop: () -> Unit = {},
)

/** The slim row under the text box: `+` and the controls (scrolling sideways), then send, stop or the mic. */
@Composable
internal fun ComposerControlRow(
    settings: ComposerSettings,
    actions: ComposerActions,
    flags: ComposerFlags,
    onSheet: (ControlSheet?) -> Unit,
    onAsideChange: ((Boolean) -> Unit)?,
    send: ComposerSendActions,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = Spacing.xs, end = Spacing.sm, bottom = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val agent = settings.agents?.chosenAgent
            if (agent != null) {
                // Home with a coding agent picked: its chat has its own model, thinking and tools, so only the agent shows.
                ComposerAgentPill(agent, settings.agents.where.machine(settings.agents.chosenPlace?.hostId)?.alias, flags, onSheet)
            } else {
                BarButton(LocusIcons.Add, stringResource(R.string.chat_composer_more), enabled = flags.controlsEnabled, onClick = { onSheet(ControlSheet.More) })
                AsidePill(flags, onAsideChange)
                ComposerStatePills(settings.controls, temporaryOffered = actions.setTemporary != null, flags, onSheet)
                ComposerModelPills(settings, flags, onSheet)
                ComposerToolsButton(settings.controls, flags, onSheet)
            }
        }
        Row(Modifier.padding(start = Spacing.xs)) {
            if (flags.micBesideSend) ComposerMic(listening = false, send)
            ComposerSendAction(flags, send)
        }
    }
}

/**
 * Side questions (`/btw`) without typing the command: offered while the task runs, and shown while on.
 * Unlike the other controls it works mid-task, since it never touches the task.
 */
@Composable
private fun AsidePill(flags: ComposerFlags, onAsideChange: ((Boolean) -> Unit)?) {
    val aside = flags.aside
    if (onAsideChange != null && (flags.running || aside)) {
        BarPill(
            label = stringResource(R.string.chat_composer_aside),
            icon = LocusIcons.Chats,
            active = aside,
            enabled = flags.enabled,
            description = stringResource(R.string.chat_composer_aside_description),
            state = stringResource(if (aside) R.string.chat_composer_on else R.string.chat_composer_off),
            onClickLabel = stringResource(if (aside) R.string.chat_composer_aside_to_task else R.string.chat_composer_aside_ask),
            onClick = { onAsideChange(!aside) },
        )
    }
}

/** Auto, or the chat's mode while it isn't Full: opens the sheet where both are set. */
@Composable
internal fun ModePill(label: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    BarPill(
        label = label,
        icon = icon,
        active = true,
        enabled = enabled,
        description = stringResource(R.string.chat_composer_mode),
        state = label,
        onClickLabel = stringResource(R.string.chat_composer_mode_change),
        onClick = onClick,
    )
}

/** The chat mode, temporary, plan and compare pills, each while it differs from the default. */
@Composable
private fun ComposerStatePills(controls: ChatControls, temporaryOffered: Boolean, flags: ComposerFlags, onSheet: (ControlSheet?) -> Unit) {
    val controlsEnabled = flags.controlsEnabled
    // Chat mode and plan mode are set in the + sheet; first in the bar, so they stay in view on
    // narrow phones, while they differ from the default. Each opens where it's changed.
    val onMode = { onSheet(ControlSheet.Mode) }
    if (controls.auto) ModePill(stringResource(R.string.chat_mode_auto), LocusIcons.Play, controlsEnabled, onMode)
    if (controls.mode != ChatMode.FULL) ModePill(stringResource(controls.mode.labelRes), LocusIcons.Shield, controlsEnabled, onMode)
    // Home: the chat the ask bar starts will be temporary. In a chat, the header says so instead.
    if (controls.temporary && temporaryOffered) {
        BarPill(
            label = stringResource(R.string.chat_temporary_marker),
            icon = LocusIcons.EyeOff,
            active = true,
            enabled = controlsEnabled,
            description = stringResource(R.string.chat_temporary_description),
            state = stringResource(R.string.chat_composer_on),
            onClickLabel = stringResource(R.string.chat_composer_temporary_about),
            onClick = { onSheet(ControlSheet.Temporary) },
        )
    }
    if (controls.planMode) {
        BarPill(
            label = stringResource(R.string.chat_composer_plan),
            icon = LocusIcons.Note,
            active = true,
            enabled = controlsEnabled,
            description = stringResource(R.string.chat_composer_plan_mode),
            state = stringResource(R.string.chat_composer_on),
            onClickLabel = stringResource(R.string.chat_composer_plan_change),
            onClick = { onSheet(ControlSheet.More) },
        )
    }
    // Compare models: the second model the next message also goes to, until it's sent.
    controls.compare?.let { cmp ->
        BarPill(
            label = stringResource(R.string.chat_compare_pill, modelLabel(cmp.ref)).takeUnless { flags.running },
            icon = LocusIcons.Layers,
            active = true,
            enabled = controlsEnabled,
            description = stringResource(R.string.chat_compare_pill_description, cmp.label),
            state = stringResource(R.string.chat_composer_on),
            onClickLabel = stringResource(R.string.chat_compare_pill_change),
            onClick = { onSheet(ControlSheet.Compare) },
        )
    }
}

/** The coding agent the next chat starts with (home): its logo, its name and the machine it runs on ([machine] null: the phone), opening the model sheet to change it. */
@Composable
private fun ComposerAgentPill(agent: dev.locus.feature.chat.agents.AgentRow, machine: String?, flags: ComposerFlags, onSheet: (ControlSheet?) -> Unit) {
    BarPill(
        label = listOfNotNull(agent.spec.name, machine).joinToString(" · "),
        active = true,
        enabled = flags.controlsEnabled,
        description = stringResource(R.string.agents_pill_description, agent.spec.name) + machine?.let { ", " + stringResource(R.string.agents_where_on_machine, it) }.orEmpty(),
        onClickLabel = stringResource(R.string.chat_composer_model_change),
        onClick = { onSheet(ControlSheet.Model) },
        leading = { dev.locus.feature.chat.agents.AgentLogo(agent.spec, size = IconSize.medium) },
    )
}

/** The model as logo + short name, and thinking where the provider has it. */
@Composable
private fun ComposerModelPills(settings: ComposerSettings, flags: ComposerFlags, onSheet: (ControlSheet?) -> Unit) {
    val controls = settings.controls
    val provider = settings.provider ?: return
    BarPill(
        // While a task runs the Aside pill and Stop take the row: the model shows as its badge
        // alone (named for TalkBack) rather than a name cut off at the edge.
        label = composerModelName(controls, provider).takeUnless { flags.running },
        active = controls.modelOverridden,
        enabled = flags.controlsEnabled && settings.providers.isNotEmpty(),
        description = stringResource(R.string.chat_composer_model, composerModelName(controls, provider)),
        onClickLabel = stringResource(R.string.chat_composer_model_change),
        onClick = { onSheet(ControlSheet.Model) },
        leading = { ProviderBadge(provider.name, provider.baseUrl, provider.onDevice, size = IconSize.medium, model = controls.model) },
    )
    if (provider.supportsEffort) {
        BarPill(
            label = stringResource(controls.effort.labelRes).takeIf { controls.effortOverridden },
            icon = ChatGlyphs.Thought,
            active = controls.effortOverridden,
            enabled = flags.controlsEnabled,
            description = stringResource(R.string.chat_composer_thinking, stringResource(controls.effort.labelRes)),
            onClickLabel = stringResource(R.string.chat_composer_thinking_change),
            onClick = { onSheet(ControlSheet.Effort) },
        )
    }
}

/** Tools: tinted with a count while some are off, or when the chat has none. */
@Composable
private fun ComposerToolsButton(controls: ChatControls, flags: ComposerFlags, onSheet: (ControlSheet?) -> Unit) {
    BarButton(
        LocusIcons.Tool,
        stringResource(R.string.chat_composer_tools),
        enabled = flags.controlsEnabled,
        active = controls.chatOnly || controls.disabledCount > 0,
        badge = controls.disabledCount.takeIf { it > 0 && !controls.chatOnly },
        state = when {
            controls.chatOnly -> stringResource(R.string.chat_composer_tools_none)
            controls.disabledCount > 0 -> pluralStringResource(R.plurals.chat_composer_tools_off, controls.disabledCount, controls.disabledCount)
            else -> stringResource(R.string.chat_composer_tools_all)
        },
        onClick = { onSheet(ControlSheet.Tools) },
    )
}

/** Send, off, while files are copied in; Stop while the task runs and nothing is typed, the mic while the box is empty, else Send (queue, answer or aside), the mic beside it to go on dictating. */
@Composable
internal fun ComposerSendAction(flags: ComposerFlags, send: ComposerSendActions) {
    val canSend = flags.canSend
    when {
        // Send stays in its place, off, rather than turning into the mic while the files are copied in.
        flags.waitsForFiles -> RoundAction(
            LocusIcons.Send,
            stringResource(R.string.chat_composer_send_waits),
            MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill),
            MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.disabled),
            enabled = false,
            onClick = {},
        )
        flags.running && !canSend -> RoundAction(LocusIcons.Stop, stringResource(R.string.chat_composer_stop), MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.surface, onClick = send.onStop)
        !canSend && flags.canListen && flags.enabled -> ComposerMic(flags.listening, send)
        else -> RoundAction(
            LocusIcons.Send,
            stringResource(
                when {
                    flags.asking -> R.string.chat_composer_send_aside
                    flags.running && !flags.answering -> R.string.chat_composer_send_tell
                    else -> R.string.chat_composer_send
                },
            ),
            if (canSend) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill),
            if (canSend) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.disabled),
            enabled = canSend,
            onClick = send.onSend,
        )
    }
}

/** The box grows to this many lines, then scrolls. */
private const val MAX_LINES = 6
