package dev.locus.feature.chat.agents

import androidx.compose.ui.text.style.TextDirection
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.directionShown
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.agent.tools.EditPreview
import dev.locus.core.data.acp.AcpLocation
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalTerminalView
import dev.locus.core.data.acp.PhoneModes
import dev.locus.core.data.acp.ProjectFiles
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.accentFor
import dev.locus.core.ui.FileDiffRows
import dev.locus.feature.chat.ChatDiffHighlighter
import dev.locus.feature.chat.CodeBlock
import dev.locus.feature.chat.R
import dev.locus.feature.chat.SHOWN_IN_FULL
import dev.locus.feature.chat.StepsCard
import dev.locus.feature.chat.ToolRowStatus
import dev.locus.feature.chat.ToolStepRow
import dev.locus.feature.chat.Work
import dev.locus.feature.chat.WorkKind
import dev.locus.feature.chat.workLine

/** A run of the agent's tool calls in the normal chat's steps card ([StepsCard]), narration and thoughts between them. */
@Composable
internal fun ExternalSteps(row: ExternalRow.Steps, live: LiveParts, extras: TranscriptExtras) {
    val calls = row.calls
    val working = row.working
    val resources = LocalResources.current
    StepsCard(
        firstKey = row.steps.first().key,
        line = remember(calls, resources) { workLine(resources, externalWork(calls.map { it.call }), calls.size) },
        collapsible = calls.size > SHOWN_IN_FULL,
        failed = calls.count { it.call.status == AcpToolStatus.FAILED && !it.blocked },
        anyRunning = working && calls.any { it.call.status.running },
        latestNote = (row.steps.lastOrNull { it is ExternalItem.Agent } as ExternalItem.Agent?)?.text,
        // Folded, the latest narration as the agent wrote it, two lines of it: nothing taken out of it.
        note = { n -> NarrationPreview(n) },
        // What Auto said no to stays in sight, the latest two, as Locus's own chats keep theirs above the box.
        folded = calls.filter { it.blocked }.takeLast(2).takeIf { it.isNotEmpty() }?.let { blocked ->
            { Column { blocked.forEach { ExternalToolRow(it, working, live, extras) } } }
        },
        list = {
            row.steps.forEach { step ->
                when (step) {
                    is ExternalItem.Tool -> ExternalToolRow(step, working, live, extras)
                    is ExternalItem.Agent -> NarrationNote(step.text)
                    is ExternalItem.Thought -> LiveThought(step, live, inSteps = true, Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs))
                    else -> Unit
                }
                if (step !is ExternalItem.Tool) ShortenedNote(step, extras.fullTexts, Modifier.padding(horizontal = Spacing.md))
            }
        },
    )
}

/** What the agent's finished [calls] did, for the work line: a kind of tool it doesn't say, or one that failed, isn't guessed at. */
internal fun externalWork(calls: List<AcpToolCall>): List<Work> = calls.filter { it.status == AcpToolStatus.COMPLETED }.map { call ->
    val file = call.locations.firstOrNull()?.path
    when (call.kind) {
        AcpToolKind.READ -> Work(WorkKind.READ, file)
        AcpToolKind.EDIT, AcpToolKind.DELETE, AcpToolKind.MOVE ->
            Work(WorkKind.CHANGED, file ?: call.content.filterIsInstance<AcpToolContent.Diff>().firstOrNull()?.path)
        AcpToolKind.EXECUTE -> Work(WorkKind.COMMANDS)
        AcpToolKind.FETCH -> Work(WorkKind.PAGES)
        AcpToolKind.SEARCH -> Work(WorkKind.LOOKED)
        AcpToolKind.THINK, AcpToolKind.SWITCH_MODE, AcpToolKind.OTHER -> Work(WorkKind.OTHER)
    }
}

/**
 * One of the agent's tool calls as a step row ([ToolStepRow]): tap for its input, output and diffs. Agents put
 * whole commands in titles: two lines show, and a tap shows the rest, with `code` drawn as code.
 */
@Composable
private fun ExternalToolRow(item: ExternalItem.Tool, working: Boolean, live: LiveParts, extras: TranscriptExtras) {
    // While it runs, its output comes from [live]: only this row redraws as it grows.
    val call = live.steps().call(item)
    val terminals = live.terminals
    val texts = call.content.filterIsInstance<AcpToolContent.Text>().filter { it.text.isNotBlank() }
    val diffs = call.content.filterIsInstance<AcpToolContent.Diff>()
    val hasDetails = call.input != null || texts.isNotEmpty() || diffs.isNotEmpty() || call.locations.size > 1
    ToolStepRow(
        key = item.key,
        icon = accentFor(call.kind.toolName()).second,
        label = call.title.ifBlank { stringResource(R.string.external_tool_untitled) },
        muted = item.blocked,
        status = if (item.blocked) ToolRowStatus.Said(stringResource(R.string.chat_screen_reviewer_blocked), critical = false) else toolStatus(call, working),
        extras = { open ->
            ToolExtras(call, working, terminals, extras.files, extras.tools)
            // Auto answered for the user: why it said no always shows, why it said yes once the row is open.
            item.review?.takeIf { item.blocked || open }?.let { said ->
                val line = if (item.blocked) said.reason else stringResource(R.string.external_tool_reviewer_allowed, said.reason)
                SupportingText(directionShown(line), Modifier.padding(start = IconSize.large + Spacing.sm, top = Spacing.xs))
            }
            // Shortened for storage: said under the title, open or closed, so the cut output reads as such.
            ShortenedNote(item, extras.fullTexts, Modifier.padding(start = IconSize.large + Spacing.sm))
            extras.sandboxNote?.takeIf { PhoneModes.sandboxFailed(call) }?.let { SupportingText(it, Modifier.padding(start = IconSize.large + Spacing.sm, top = Spacing.xs)) }
        },
        details = if (!hasDetails) null else { { ToolDetails(call, texts, diffs) } },
        labelLines = TITLE_LINES,
        expandable = call.title.length > LONG_TITLE || item.review != null,
        codeInLabel = true,
    )
}

/** A closed tool row's title lines; open, it shows whole. */
private const val TITLE_LINES = 2

/** A title this long may not fit two lines on a phone: the row opens to show it whole even without details. */
private const val LONG_TITLE = 60

/** Running (while the turn runs), not run (the turn ended first), done, or failed. */
@Composable
private fun toolStatus(call: AcpToolCall, working: Boolean): ToolRowStatus = when {
    call.status.running && working -> ToolRowStatus.Running
    call.status.running -> ToolRowStatus.Said(stringResource(R.string.chat_screen_not_run), critical = false)
    call.status == AcpToolStatus.COMPLETED -> ToolRowStatus.Done
    else -> ToolRowStatus.Said(stringResource(R.string.external_tool_failed), critical = true)
}

/** Under the title, always shown: the file it's about, its terminals, and the files it made. */
@Composable
private fun ToolExtras(call: AcpToolCall, working: Boolean, terminals: () -> Map<String, ExternalTerminalView>, files: Map<String, ExternalFileView>, actions: ExternalToolActions) {
    val inset = Modifier.padding(start = IconSize.large + Spacing.sm, top = Spacing.xs)
    call.locations.firstOrNull()?.let { loc -> LocationLine(loc, call.title, actions.onOpenFile, inset) }
    call.content.filterIsInstance<AcpToolContent.Terminal>().forEach { t ->
        // Read here, so a terminal's output recomposes its block alone.
        TerminalBlock(terminals()[t.id], t, working, actions.onStopTerminal, inset)
    }
    val made = call.content.filterIsInstance<AcpToolContent.File>().map { it.file }
    if (made.isNotEmpty()) ToolFiles(call.id, made, files, inset)
}

/** Tapped open: every file it's about, its input, its text output and its diffs. */
@Composable
private fun ToolDetails(call: AcpToolCall, texts: List<AcpToolContent.Text>, diffs: List<AcpToolContent.Diff>) {
    if (call.locations.size > 1) SupportingText(call.locations.joinToString("\n") { it.label() }, style = LocusType.supporting.copy(textDirection = TextDirection.Ltr))
    call.input?.let { CodeBlock(stringResource(R.string.chat_screen_input), it) }
    texts.forEach { CodeBlock(stringResource(R.string.chat_screen_result), it.text) }
    diffs.forEach { c ->
        val diff = remember(c) { EditPreview.of(c.path, c.oldText, c.newText) }
        // The file's name is what to keep when the path doesn't fit: cut in the middle.
        SupportingText(c.path.removePrefix(ProjectFiles.GUEST_ROOT + "/"), style = LocusType.supporting.copy(textDirection = TextDirection.Ltr), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
        FileDiffRows(diff, highlighter = ChatDiffHighlighter)
    }
}

private fun AcpLocation.label(): String = if (line != null) "$path:$line" else path

/** The file the call is about, under its title: tap to open it at its line in Locus's viewer, when it's a project file on the phone. */
@Composable
private fun LocationLine(location: AcpLocation, title: String, onOpen: ((String, Int?) -> Unit)?, modifier: Modifier = Modifier) {
    val label = location.label()
    if (label == title) return
    val openable = onOpen != null && location.path.startsWith(ProjectFiles.GUEST_ROOT + "/")
    val shown = location.path.removePrefix(ProjectFiles.GUEST_ROOT + "/").let { if (location.line != null) "$it:${location.line}" else it }
    if (openable) {
        Text(
            shown,
            modifier.clip(MaterialTheme.shapes.small)
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.external_tool_open_file)) { onOpen?.invoke(location.path, location.line) }
                .heightIn(min = Sizes.touchTarget).wrapContentHeight(Alignment.CenterVertically),
            style = LocusType.path.directedBy(shown),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            // The file's name and line are what to keep when the path doesn't fit: cut in the middle.
            overflow = TextOverflow.MiddleEllipsis,
        )
    } else {
        SupportingText(shown, modifier, style = LocusType.path, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    }
}

/** A terminal the agent runs a command in: its output as it comes, Stop while it runs, and how it ended. */
@Composable
private fun TerminalBlock(live: ExternalTerminalView?, kept: AcpToolContent.Terminal, working: Boolean, onStop: (String) -> Unit, modifier: Modifier = Modifier) {
    val output = live?.output ?: kept.output.orEmpty()
    val truncated = live?.truncated ?: kept.truncated
    val running = live?.running == true && working
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (truncated) SupportingText(stringResource(R.string.external_terminal_truncated))
        if (output.isNotEmpty()) OutputBlock(output.takeLast(AcpToolContent.MAX_TEXT), follow = running)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TerminalEnd(live, kept, running, Modifier.weight(1f))
            if (running) TextButton(onClick = { onStop(kept.id) }) { Text(stringResource(R.string.external_terminal_stop)) }
        }
    }
}

/** How the command stands: running, ended by a signal or with its exit code, or (never started here) just a terminal. */
@Composable
private fun TerminalEnd(live: ExternalTerminalView?, kept: AcpToolContent.Terminal, running: Boolean, modifier: Modifier = Modifier) {
    val exitCode = live?.exit?.exitCode ?: kept.exitCode
    val signal = live?.exit?.signal ?: kept.signal
    when {
        running -> SupportingText(stringResource(R.string.external_terminal_running), modifier)
        signal != null -> SupportingText(stringResource(R.string.external_terminal_signal, signal), modifier)
        exitCode != null -> SupportingText(stringResource(R.string.external_terminal_exit, exitCode), modifier, style = LocusType.mono)
        live == null && kept.output == null -> SupportingText(stringResource(R.string.external_tool_terminal), modifier)
        else -> Spacer(modifier)
    }
}

/** A tool's text output: scrolls in place past a few lines; with [follow], kept at its end as it grows. */
@Composable
internal fun OutputBlock(text: String, follow: Boolean = false) {
    val scroll = rememberScrollState()
    if (follow) LaunchedEffect(text.length) { scroll.scrollTo(scroll.maxValue) }
    CodeSurface(Modifier.fillMaxWidth()) {
        SelectionContainer {
            Text(
                text,
                Modifier.heightIn(max = Sizes.inlineScroll).verticalScroll(scroll).padding(horizontal = Spacing.md, vertical = Spacing.sm),
                style = LocusType.code,
            )
        }
    }
}
