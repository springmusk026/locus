package dev.locus.feature.chat.agents

import dev.locus.core.ui.rememberAskedInView
import dev.locus.core.ui.AskedInView
import dev.locus.core.ui.ApprovalFrame
import dev.locus.core.ui.ApprovalButtons
import dev.locus.core.ui.AllowFor
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.ButtonSpec
import androidx.compose.ui.Alignment
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.text.AnnotatedString
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.CallTexts
import dev.locus.core.agent.FileDiff
import dev.locus.core.agent.ShownElsewhere
import dev.locus.core.agent.argumentsOf
import dev.locus.core.agent.unsaidArguments
import dev.locus.core.agent.tools.EditPreview
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.command
import dev.locus.core.data.acp.comment
import dev.locus.core.data.acp.cut
import dev.locus.core.data.acp.fields
import dev.locus.core.data.acp.textsBeside
import dev.locus.core.data.acp.title
import dev.locus.core.data.acp.words
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.codeSpans
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.directionShown
import dev.locus.core.ui.ApprovalCommand
import dev.locus.core.ui.ApprovalHeader
import dev.locus.core.ui.ApprovalPreviewRows
import dev.locus.core.ui.ApprovalReasons
import dev.locus.core.ui.FileDiffRows
import dev.locus.core.ui.NotificationsOffLine
import dev.locus.core.ui.prettyJson
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.feature.chat.ChatDiffHighlighter
import dev.locus.feature.chat.R
import dev.locus.core.ui.R as UiR

/**
 * A coding agent asks before a tool call: Locus's own approval card ([dev.locus.core.ui.ApprovalCard]) for a call Locus
 * doesn't run, made of the same parts. The title says what kind of thing it wants; under it stand the agent's words, the
 * command, every change to a file, and the agent's own options as the answers ([PermissionAnswers]). In the chat's dock it
 * is [pinned]; [after] more requests wait behind it.
 */
@Composable
internal fun PermissionCard(permission: ExternalPermission, agentName: String, pinned: Boolean = false, after: Int = 0, onAnswer: (Long, String?) -> Unit) {
    val call = permission.call
    val asks = remember(call) { PermissionAsks.of(call) }
    // An input Locus can't list field by field is open from the start: nothing is allowed unseen.
    var details by rememberSaveable(permission.id) { mutableStateOf(asks.unreadable) }
    val answers = PermissionOptions.of(permission.options.map { it to optionLabel(it, permission.fromLocus) }, mayFold = call.kind != AcpToolKind.SWITCH_MODE)
    // A list of the agent's own choices is as long as it is: the card scrolls, and they stand under all of it.
    val fixed = pinned && answers.two != null
    val inView = rememberAskedInView(permission.id, fixed)
    val answer = { option: AcpPermissionOption -> onAnswer(permission.id, option.id) }
    val place = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs)
    val card = @Composable { modifier: Modifier ->
        val button = @Composable { DetailsButton(details) { details = !details } }
        ApprovalFrame(
            inView, modifier, pinned = fixed, quietEnd = call.input != null && !inView.low,
            details = if (call.input != null && inView.low) ({ button() }) else null,
            asked = { Asked(permission, asks, agentName, answers, inView, after, details, answer) },
        ) {
            PermissionAnswers(answers, inView, answer)
            if (call.input != null && !inView.low) button()
        }
    }
    if (pinned && !fixed) Column(Modifier.verticalScroll(rememberScrollState())) { card(place) } else card(place)
}

@Composable
private fun Asked(
    permission: ExternalPermission,
    asks: PermissionAsks,
    agentName: String,
    answers: PermissionOptions,
    inView: AskedInView,
    after: Int,
    details: Boolean,
    onAnswer: (AcpPermissionOption) -> Unit,
) {
    val call = permission.call
    val showRest = stringResource(UiR.string.ui_approval_show_rest)
    ApprovalHeader(
        stringResource(permission.title, agentName),
        byline = if (after > 0) stringResource(R.string.external_permission_after, after) else null,
        tool = call.kind.toolName().takeIf { !inView.low },
        // A yes only once all of it was in view, for TalkBack's menu too.
        actions = answers.all.filter { inView.whole || it.first.kind?.allows == false }.map { (option, label) -> CustomAccessibilityAction(label) { onAnswer(option); true } } +
            listOfNotNull(if (inView.whole) null else CustomAccessibilityAction(showRest) { inView.showMore(); true }),
    )
    // Whole, with its `code` as code: what's asked is read in full before it's allowed.
    asks.words?.let { SupportingText(codeSpans(directionShown(it)), Modifier.padding(top = Spacing.xs), style = LocusType.rowSupporting.directedBy(it)) }
    asks.command?.let { ApprovalCommand(it, Modifier.padding(top = Spacing.md)) }
    ApprovalReasons(if (permission.fromLocus) listOf(stringResource(R.string.external_permission_locus_body)) else emptyList(), shown = asks.shown)
    // With notifications off, the agent's next request would wait unseen while Locus is in the background.
    NotificationsOffLine(Modifier.padding(top = Spacing.xs))
    asks.diffs.forEach { diff ->
        SupportingText(directionShown(diff.path), Modifier.padding(top = Spacing.sm), style = LocusType.path)
        FileDiffRows(diff, highlighter = ChatDiffHighlighter)
    }
    asks.texts.forEach { SupportingText(codeSpans(directionShown(it)), Modifier.padding(top = Spacing.sm), style = LocusType.rowSupporting.directedBy(it)) }
    ApprovalPreviewRows(asks.fields)
    if (call.cut) ApprovalReasons(listOf(stringResource(R.string.external_permission_cut, agentName)))
    // Part of what is asked while it's open, so an input Locus can't list is in view before a yes to it.
    if (details) call.input?.let { ApprovalCommand(prettyJson(it), Modifier.padding(top = Spacing.md), style = LocusType.code) }
}

/** What the card shows of a call: the agent's [words], the [command] once, each change, other [texts], and a row for all the rest it sent ([fields]). */
internal data class PermissionAsks(
    val words: String?,
    val command: String?,
    val diffs: List<FileDiff>,
    val texts: List<String>,
    /** What else there is to the call: the values of its input (an address, a search) by the agent's name for each, the files and places it names. */
    val fields: ApprovalPreview,
    /** The input isn't an object of fields, so it is shown as it came. */
    val unreadable: Boolean,
) {
    /** The texts as the agent sent them, to look for characters that can't be seen; a change counts its own. */
    val shown: List<String> get() = listOfNotNull(words, command) + texts + diffs.map { it.path } + fields.allRows.flatMap { listOf(it.label, it.value) }

    companion object {
        fun of(call: AcpToolCall): PermissionAsks {
            val command = call.command
            val words = call.words
            val diffs = call.content.filterIsInstance<AcpToolContent.Diff>().map { EditPreview.of(it.path, it.oldText, it.newText) }
            val texts = call.textsBeside(words.orEmpty())
            // Beside a command the agent's words say nothing of the rest of its input: each value has a row, the folder too.
            val line = if (command == null) (listOfNotNull(words) + texts).joinToString("\n") else ""
            // Held against what is drawn, line by line: a change's file may be longer than its changed lines.
            val changes = diffs.flatMap { listOf(it.path) + it.shownTexts() }
            val shown = listOfNotNull("command", "description".takeIf { !call.comment.isNullOrBlank() }).takeIf { command != null }.orEmpty()
            val rows = unsaidArguments(call.fields, CallTexts(line, changes, byAgent = true), elsewhere = ShownElsewhere(shown.toSet())).rows
            val values = rows.map { it.value } + diffs.map { it.path }
            // An agent's words can name a place and say the opposite of what is done there.
            val places = places(call).filterNot { row -> row.value in values || row.value == line }
            val unreadable = call.input != null && argumentsOf(call.input.orEmpty()) == null
            return PermissionAsks(words, command, diffs, texts, ApprovalPreview(rows + places), unreadable)
        }

        /** The files, pictures and terminals the call shows, and where it says it works ("a.txt:12"). */
        private fun places(call: AcpToolCall): List<ApprovalPreview.Row> {
            val shown = call.content.mapNotNull {
                when (it) {
                    is AcpToolContent.File -> fileRow(it.file.path.ifBlank { it.file.name })
                    is AcpToolContent.Terminal -> ApprovalPreview.Row("terminal", it.output?.ifBlank { null } ?: it.id)
                    is AcpToolContent.Text, is AcpToolContent.Diff -> null
                }
            }
            return (shown + call.locations.map { at -> fileRow(at.line?.let { "${at.path}:$it" } ?: at.path) }).distinct()
        }

        private fun fileRow(place: String) = ApprovalLineText(ApprovalPhrase.ROW_FILE).let { ApprovalPreview.Row(it.english, place, labelText = it) }
    }
}

/** The option in the agent's words, whatever id it gave it; Locus's own two ([ours]) in the app's. */
@Composable
private fun optionLabel(option: AcpPermissionOption, ours: Boolean): String = when {
    ours && option.id == ExternalAgentSession.ALLOW -> stringResource(R.string.external_permission_allow)
    ours && option.id == ExternalAgentSession.REJECT -> stringResource(R.string.external_permission_deny)
    else -> option.name
}

/**
 * The agent's options with their labels. [two] when they are a plain Allow and Deny as on Locus's card, the allow with at
 * most one [wider] one, which stands as Always beside Once. Any other set (a plan's choices, two wider allows, "always
 * reject", a kind Locus doesn't know) is a list of buttons in the agent's own words, so no choice is out of sight.
 */
private class PermissionOptions(val all: List<Pair<AcpPermissionOption, String>>, val two: Pair<Pair<AcpPermissionOption, String>, Pair<AcpPermissionOption, String>>?, val wider: Pair<AcpPermissionOption, String>?) {
    companion object {
        fun of(options: List<Pair<AcpPermissionOption, String>>, mayFold: Boolean): PermissionOptions {
            val wider = options.filter { it.first.kind == AcpOptionKind.ALLOW_ALWAYS }
            if (!mayFold || wider.size > 1 || !splits(options.map { it.first })) return PermissionOptions(options, null, null)
            return PermissionOptions(options, options.first { it.first.kind == AcpOptionKind.ALLOW_ONCE } to options.first { it.first.kind == AcpOptionKind.REJECT_ONCE }, wider.firstOrNull())
        }
    }
}

@Composable
private fun PermissionAnswers(options: PermissionOptions, inView: AskedInView, onAnswer: (AcpPermissionOption) -> Unit) {
    val two = options.two
    if (two == null) {
        OptionList(options.all, onAnswer)
        return
    }
    val (once, reject) = two
    // Once on every new request, whatever was chosen on the last one.
    var always by remember(options.all.map { it.first.id }, inView) { mutableStateOf(false) }
    val wider = options.wider
    val chosen = wider?.takeIf { always } ?: once
    if (wider != null) {
        AllowFor(
            // What it allows, in the agent's words: only the agent knows how far its "always" goes.
            AnnotatedString(chosen.second),
            reach = null,
            choices = listOf(stringResource(UiR.string.ui_approval_once), stringResource(UiR.string.ui_approval_always)),
            chosen = if (always) 1 else 0,
            onChoose = { always = it == 1 },
        )
    }
    val allow = when {
        wider == null -> once.second
        always -> stringResource(UiR.string.ui_approval_allow_always)
        else -> stringResource(UiR.string.ui_approval_allow)
    }
    ApprovalButtons(inView, deny = ButtonSpec(reject.second, { onAnswer(reject.first) }), allow = ButtonSpec(allow, { onAnswer(chosen.first) }))
}

@Composable
private fun OptionList(options: List<Pair<AcpPermissionOption, String>>, onAnswer: (AcpPermissionOption) -> Unit) {
    val primary = (options.firstOrNull { it.first.kind == AcpOptionKind.ALLOW_ONCE } ?: options.firstOrNull { it.first.kind?.allows == true })?.first
    Column(Modifier.fillMaxWidth().padding(top = Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        options.sortedBy { stackOrder(it.first, primary) }.forEach { (option, label) ->
            MainButton(label, { onAnswer(option) }, Modifier.fillMaxWidth(), tonal = option != primary)
        }
    }
}

/** Shows or hides the raw input. */
@Composable
private fun DetailsButton(open: Boolean, onToggle: () -> Unit) = Box(Modifier.fillMaxWidth().padding(top = Spacing.xs), contentAlignment = Alignment.Center) {
    TextButton(onClick = onToggle, contentPadding = PaddingValues(horizontal = Spacing.sm)) {
        Text(stringResource(if (open) UiR.string.ui_approval_hide_details else UiR.string.ui_approval_details))
    }
}

/** One allow-once, one reject-once and, at most, wider allows. */
internal fun splits(options: List<AcpPermissionOption>): Boolean =
    options.count { it.kind == AcpOptionKind.ALLOW_ONCE } == 1 && options.count { it.kind == AcpOptionKind.REJECT_ONCE } == 1 &&
        options.all { it.kind == AcpOptionKind.ALLOW_ONCE || it.kind == AcpOptionKind.ALLOW_ALWAYS || it.kind == AcpOptionKind.REJECT_ONCE }

/** The primary first, the other allows, then the rejects last. */
private fun stackOrder(option: AcpPermissionOption, primary: AcpPermissionOption?): Int = when {
    option == primary -> 0
    option.kind?.allows == false -> 2
    else -> 1
}
