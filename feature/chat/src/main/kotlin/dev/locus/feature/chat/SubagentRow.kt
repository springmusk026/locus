package dev.locus.feature.chat

import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.ui.NoteText
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.directedBy
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.labelRes
import dev.locus.core.ui.largeFont
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.locus.core.data.agent.SubagentRunner
import dev.locus.core.data.agent.SubagentView
import dev.locus.core.designsystem.TextArea
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CodeTextStyle
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.SettingsActionFor
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusDot
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.accentFor
import dev.locus.core.designsystem.compactCount
import dev.locus.core.model.HelperStop
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.SubagentStatus
import dev.locus.core.model.SubagentTools
import dev.locus.core.designsystem.localizedToolActivity
import dev.locus.core.designsystem.localizedToolLabel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Reaches the app-wide helper runner from a row, without threading it through the chat's view model. */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface SubagentEntryPoint {
    fun subagents(): SubagentRunner
}

@Composable
private fun rememberSubagents(): SubagentRunner {
    val app = LocalContext.current.applicationContext
    return remember(app) { EntryPointAccessors.fromApplication(app, SubagentEntryPoint::class.java).subagents() }
}

/**
 * One helper (an `agent_spawn` call, or an `agent_send` that continued one) in the parent's steps
 * card: its model, label, live step count, current tool, tokens and status, with Steer and Stop while
 * it works. Tap to read its transcript.
 */
@Composable
internal fun SubagentRow(item: ChatItem.ToolCall) {
    val runner = rememberSubagents()
    val callId = item.key.substringAfter(':')
    val args = remember(item.argumentsJson) { runCatching { Json.parseToJsonElement(item.argumentsJson) as JsonObject }.getOrNull() }
    val continuing = item.name == SubagentTools.SEND
    val agentId = (args?.get("agent_id") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    val flow = remember(callId, agentId) { if (continuing) runner.observeById(agentId) else runner.observeByCall(callId) }
    val view by flow.collectAsStateWithLifecycle(initialValue = null)
    val task = (args?.get(if (continuing) "message" else "task") as? JsonPrimitive)?.contentOrNull.orEmpty()
    var open by rememberSaveable(item.key) { mutableStateOf(false) }
    var steering by rememberSaveable(item.key) { mutableStateOf(false) }

    val helper = view
    // A refused agent_send (still working, another chat's, a limit) answers with an error that isn't a report.
    val refusedSend = continuing && item.result?.let { it.isError && !it.content.startsWith("<subagent_report") } == true
    if (helper == null || refusedSend) {
        // Not started (refused, or still being set up): a plain step with the reason.
        RefusedSpawn(item)
        return
    }
    // Why it stopped early: live in this process, else from its report's `stopped` attribute (a foreground spawn's result).
    val stop = helper.stop ?: HelperStop.fromReport(item.result?.content)
    val partial = helper.partial || (stop != null && stop != HelperStop.CANCELLED && helper.steps > 0)
    SheetWhen(open) { SubagentTranscriptSheet(helper, task, runner, partialNote = partialNote(stop).takeIf { partial }, partialNoteSettings = partialNoteSettings(stop), onSteer = { steering = true }, onDismiss = { open = false }) }
    SheetWhen(steering) { SteerDialog(helper, runner, onDismiss = { steering = false }) }
    val running = helper.status == SubagentStatus.RUNNING
    // At a large font Steer and Stop go on a line of their own, so the helper's name keeps the width.
    val actionsBelow = largeFont()
    val actions = @Composable {
        TextButton(onClick = { steering = true }) { Text(stringResource(R.string.chat_helper_steer)) }
        TextButton(onClick = { runner.stop(helper.agentId) }) { Text(stringResource(R.string.chat_helper_stop)) }
    }
    Column(
        Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget).clickable { open = true }.padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ProviderBadge(helper.providerName, helper.providerBaseUrl, onDevice = false, size = IconSize.large, model = helper.model)
            Column(Modifier.weight(1f).padding(start = Spacing.sm)) {
                Text(helper.label, style = LocusType.rowSupporting.directedBy(helper.label), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (task.isNotBlank()) {
                    SupportingText(task.lineSequence().first().let { if (continuing) stringResource(R.string.chat_helper_continued_task, it) else it }, maxLines = 1)
                }
            }
            when {
                running -> {
                    if (helper.waitingApproval) StatusDot(Tone.Caution) else CurrentMark(stringResource(R.string.chat_checks_running))
                    if (!actionsBelow) Row(Modifier.padding(start = Spacing.xs)) { actions() }
                }
                helper.status == SubagentStatus.COMPLETED ->
                    Icon(LocusIcons.Check, contentDescription = stringResource(R.string.chat_helper_done), modifier = Modifier.size(IconSize.small), tint = Locus.colors.live)
                // Stopped early but handed back what it had: a result to use, not a failure. Under the
                // meta at a large font, so the name keeps the width.
                partial -> if (!actionsBelow) LocusChip(stringResource(R.string.chat_helper_partial), tone = Tone.Caution)
                else -> Text(
                    stringResource(helper.status.labelRes),
                    style = LocusType.chip,
                    color = if (helper.status == SubagentStatus.FAILED) Locus.colors.critical else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        val meta = buildString {
            append(pluralStringResource(R.plurals.chat_helper_steps, helper.steps, helper.steps))
            if (helper.tokens > 0) append(" · " + stringResource(R.string.chat_helper_tokens, compactCount(helper.tokens)))
            if (running && helper.pendingNotes > 0) append(" · " + stringResource(R.string.chat_helper_note_queued))
            // The "Partial result" chip says it returned what it had; the line says why.
            if (partial) append(" · " + partialReason(stop).asString())
            when {
                running && helper.waitingApproval -> append(" · " + stringResource(R.string.chat_helper_waiting_approval))
                running && helper.waitingNetwork -> append(" · " + stringResource(R.string.chat_helper_waiting_network))
                running && helper.currentTool != null -> append(" · ${localizedToolActivity(helper.currentTool.orEmpty()).lowercase()}")
                running && helper.background -> append(" · " + stringResource(R.string.chat_helper_background))
            }
        }
        val metaModifier = Modifier.padding(start = IconSize.large + Spacing.sm, top = Spacing.xxs)
        if (running && helper.waitingApproval) {
            // Waiting on the user: the caution shade that reads on the page.
            Text(meta, metaModifier, style = LocusType.supporting, color = Locus.colors.onCautionContainer)
        } else {
            SupportingText(meta, metaModifier)
        }
        // The buttons' labels start on the text column (their own padding pulled back).
        if (!running && partial && actionsBelow) LocusChip(stringResource(R.string.chat_helper_partial), metaModifier, tone = Tone.Caution)
        if (running && actionsBelow) Row(Modifier.padding(start = IconSize.large + Spacing.sm - Spacing.md)) { actions() }
    }
}

/** Why a helper stopped early, in a few words for its row: "timed out". */
internal fun partialReason(stop: HelperStop?): UiText = UiText.Res(
    when (stop) {
        HelperStop.TIMEOUT -> R.string.chat_helper_reason_timeout
        HelperStop.CANCELLED -> R.string.chat_helper_reason_cancelled
        HelperStop.TOKEN_BUDGET -> R.string.chat_helper_reason_tokens
        HelperStop.STEP_LIMIT -> R.string.chat_helper_reason_steps
        HelperStop.TASK_BUDGET -> R.string.chat_helper_reason_budget
        null -> R.string.chat_helper_reason_early
    },
)

@Composable
private fun RefusedSpawn(item: ChatItem.ToolCall) {
    var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
    // A touch target tall, as the steps around it ([ToolStepRow]).
    Column(
        Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget).clickable { expanded = !expanded }.padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ShapedIcon(accentFor(item.name).second, size = IconSize.large)
            Text(
                localizedToolLabel(item.name, item.argumentsJson, done = item.result != null),
                modifier = Modifier.padding(start = Spacing.sm).weight(1f),
                style = LocusType.rowSupporting,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            when {
                item.result == null -> CurrentMark(stringResource(R.string.chat_checks_running))
                item.result.isError -> SupportingText(stringResource(R.string.chat_helper_not_started), style = LocusType.chip)
            }
        }
        AnimatedVisibility(expanded && item.result != null) {
            SupportingText(item.result?.content.orEmpty().take(2_000), Modifier.padding(top = Spacing.xs))
        }
    }
}

/** A helper's whole run, read-only: its task, what it said, and each tool call with its result. */
@Composable
private fun SubagentTranscriptSheet(
    helper: SubagentView,
    task: String,
    runner: SubagentRunner,
    partialNote: UiText?,
    /** The settings page [partialNote] names, as a button that closes the sheet first; null for a note that names none. */
    partialNoteSettings: SettingsDestination?,
    onSteer: () -> Unit,
    onDismiss: () -> Unit,
) {
    val flow = remember(helper.agentId) { runner.observeTranscript(helper.agentId) }
    val messages by flow.collectAsStateWithLifecycle(initialValue = emptyList())
    val entries = remember(messages) { transcriptEntries(messages) }
    val partialResult = stringResource(R.string.chat_helper_partial)
    val status = stringResource(helper.status.labelRes)
    val subtitle = buildString {
        append(if (partialNote != null) partialResult else status)
        append(" · ${dev.locus.core.model.ModelNames.display(helper.model)}")
        if (helper.tokens > 0) append(" · " + stringResource(R.string.chat_helper_tokens, compactCount(helper.tokens)))
        // What this helper cost, at models.dev prices; left out when no price is known.
        helper.spend.label?.let { append(" · $it") }
    }
    LocusSheet(title = helper.label, subtitle = subtitle, onDismiss = onDismiss) {
        val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.75f).dp
        LazyColumn(
            Modifier.fillMaxWidth().heightIn(max = maxHeight),
            // The sheet gives the side edges: the body lines up with the title.
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            if (partialNote != null) item(key = "partial") {
                Banner(
                    partialNote.asString(), Tone.Caution, title = stringResource(R.string.chat_helper_partial), actionsBelow = partialNoteSettings != null,
                    actions = partialNoteSettings?.let { page -> { SettingsActionFor(null, page, beforeOpen = onDismiss) } },
                )
            }
            if (entries.isEmpty() && task.isNotBlank()) item { TaskBlock(task, stringResource(R.string.chat_helper_task)) }
            items(entries, key = { it.key }) { entry ->
                when (entry) {
                    is Entry.Task -> TaskBlock(entry.text, stringResource(if (entry.followUp) R.string.chat_helper_follow_up else R.string.chat_helper_task))
                    is Entry.Note -> TaskBlock(entry.text, stringResource(R.string.chat_helper_your_note))
                    is Entry.Continued -> ContinuedDivider()
                    is Entry.Said -> androidx.compose.foundation.layout.Column {
                        if (entry.text.isNotBlank()) AssistantMarkdown(entry.text)
                        ReplyPicturesView(entry.pictures)
                    }
                    is Entry.Call -> TranscriptCall(entry)
                }
            }
            if (helper.status == SubagentStatus.RUNNING) {
                item {
                    HelperWorkingLine(
                        helper.currentTool?.let { localizedToolActivity(it) } ?: stringResource(R.string.chat_helper_working),
                        onSteer = onSteer,
                        onStop = { runner.stop(helper.agentId) },
                    )
                }
            }
        }
    }
}

/**
 * Steer: a short instruction for a working helper. It reaches the helper at its next step boundary
 * (after its current tool calls), the same way a chat's queued messages do.
 */
@Composable
private fun SteerDialog(helper: SubagentView, runner: SubagentRunner, onDismiss: () -> Unit) {
    var note by rememberSaveable { mutableStateOf("") }
    val feedback = Locus.feedback
    val finishedMessage = stringResource(R.string.chat_helper_finished, helper.label)
    LocusSheet(
        title = stringResource(R.string.chat_helper_steer_title, helper.label),
        subtitle = stringResource(R.string.chat_helper_steer_subtitle),
        onDismiss = onDismiss,
        action = stringResource(R.string.chat_helper_send),
        actionEnabled = note.isNotBlank(),
        onAction = {
            if (!runner.steer(helper.agentId, note)) {
                feedback.show(finishedMessage, Tone.Caution)
            }
            onDismiss()
        },
    ) {
        LocusCard {
            TextArea(note, onValueChange = { note = it.take(MAX_NOTE_CHARS) }, placeholder = stringResource(R.string.chat_helper_steer_placeholder))
        }
    }
}

private const val MAX_NOTE_CHARS = 2_000

/** Where an `agent_send` picked the helper up again. */
@Composable
private fun ContinuedDivider() {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        HorizontalDivider(Modifier.weight(1f), thickness = Stroke.hairline, color = Locus.colors.hairline)
        SupportingText(
            stringResource(R.string.chat_helper_continued),
            modifier = Modifier.padding(horizontal = Spacing.sm),
            style = LocusType.chip,
        )
        HorizontalDivider(Modifier.weight(1f), thickness = Stroke.hairline, color = Locus.colors.hairline)
    }
}

@Composable
private fun TaskBlock(text: String, title: String) {
    Column(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill), MaterialTheme.shapes.medium)
            .padding(Spacing.md),
    ) {
        SupportingText(title, style = LocusType.chip)
        NoteText(text, Modifier.padding(top = Spacing.xs))
    }
}

@Composable
private fun TranscriptCall(entry: Entry.Call) {
    var expanded by rememberSaveable(entry.key) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .heightIn(min = Sizes.touchTarget)
            .background(Locus.colors.card, MaterialTheme.shapes.medium)
            .clickable { expanded = !expanded }
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ShapedIcon(accentFor(entry.name).second, size = IconSize.large)
            Text(
                localizedToolLabel(entry.name, entry.argumentsJson, done = entry.result != null),
                modifier = Modifier.padding(start = Spacing.sm).weight(1f),
                style = LocusType.rowSupporting,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            when {
                entry.result == null -> CurrentMark(stringResource(R.string.chat_checks_running))
                entry.result.isError -> SupportingText(stringResource(R.string.chat_helper_failed), style = LocusType.chip)
                else -> Icon(LocusIcons.Check, contentDescription = stringResource(R.string.chat_helper_done), modifier = Modifier.size(IconSize.small), tint = Locus.colors.live)
            }
        }
        AnimatedVisibility(expanded) {
            Column(Modifier.padding(top = Spacing.xs)) {
                SelectionContainer {
                    Text(
                        (entry.result?.content ?: entry.argumentsJson).take(4_000),
                        style = CodeTextStyle,
                        modifier = Modifier.padding(top = Spacing.xs),
                    )
                }
            }
        }
    }
}

internal sealed interface Entry {
    val key: String

    /** The task, or (after a [Continued] divider) a follow-up the main agent sent with agent_send. */
    data class Task(override val key: String, val text: String, val followUp: Boolean = false) : Entry
    data class Continued(override val key: String) : Entry

    /** A note the user sent with Steer while the helper worked. */
    data class Note(override val key: String, val text: String) : Entry
    data class Said(override val key: String, val text: String, val pictures: List<dev.locus.core.model.ToolExtra> = emptyList()) : Entry
    data class Call(override val key: String, val name: String, val argumentsJson: String, val result: Part.ToolResult?) : Entry
}

internal fun transcriptEntries(messages: List<Message>): List<Entry> {
    val results = dev.locus.core.model.ToolPairs.results(messages)
    var tasks = 0
    return buildList {
        messages.forEach { m ->
            when (m.role) {
                Role.USER -> m.userText.takeIf { it.isNotBlank() }?.let {
                    if (dev.locus.core.agent.tools.SubagentPrompts.isSteer(m)) {
                        add(Entry.Note(m.id, it))
                        return@let
                    }
                    // Every other message after the task is a follow-up (agent_send).
                    if (tasks++ > 0) add(Entry.Continued("${m.id}:continued"))
                    add(Entry.Task(m.id, it, followUp = tasks > 1))
                }
                Role.ASSISTANT -> {
                    if (m.text.isNotBlank() || m.replyPictures.isNotEmpty()) add(Entry.Said(m.id, m.text, m.replyPictures))
                    m.toolCalls.forEach { c -> add(Entry.Call("${m.id}:${c.id}", c.name, c.argumentsJson, results[dev.locus.core.model.ToolPairs.key(m.id, c.id)])) }
                }
                Role.TOOL -> Unit
            }
        }
    }
}
