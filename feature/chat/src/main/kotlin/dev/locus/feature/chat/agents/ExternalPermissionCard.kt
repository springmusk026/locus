package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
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
import dev.locus.core.agent.FileDiff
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
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusSplitButton
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SplitButtonItem
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.codeSpans
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.directionShown
import dev.locus.core.ui.AnswersLayout
import dev.locus.core.ui.ApprovalCommand
import dev.locus.core.ui.ApprovalHeader
import dev.locus.core.ui.ApprovalPreviewRows
import dev.locus.core.ui.ApprovalReasons
import dev.locus.core.ui.DenyButton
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
 * command, every change to a file, and the agent's own options as the answers ([PermissionAnswers]).
 */
@Composable
internal fun PermissionCard(permission: ExternalPermission, agentName: String, onAnswer: (Long, String?) -> Unit) {
    val call = permission.call
    val asks = remember(call) { PermissionAsks.of(call) }
    // An input Locus can't list field by field is open from the start: nothing is allowed unseen.
    var details by rememberSaveable(permission.id) { mutableStateOf(asks.unreadable) }
    val answer = { option: AcpPermissionOption -> onAnswer(permission.id, option.id) }
    val labels = permission.options.map { it to optionLabel(it, permission.fromLocus) }
    LocusCard(
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        outline = Locus.colors.caution.copy(alpha = Emphasis.toneOutline),
    ) {
        ApprovalHeader(
            if (permission.fromLocus) stringResource(R.string.external_permission_locus_title, agentName) else stringResource(call.kind.asks(), agentName),
            tool = call.kind.toolName(),
            actions = labels.map { (option, label) -> CustomAccessibilityAction(label) { answer(option); true } },
        )
        // Whole, with its `code` as code: what's asked is read in full before it's allowed (the dock's cards scroll).
        asks.words?.let { SupportingText(codeSpans(directionShown(it)), Modifier.padding(top = Spacing.xs), style = LocusType.rowSupporting.directedBy(it)) }
        asks.command?.let { ApprovalCommand(it, Modifier.padding(top = Spacing.sm)) }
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
        if (details) call.input?.let { ApprovalCommand(prettyJson(it), Modifier.padding(top = Spacing.sm)) }
        PermissionAnswers(labels, call.kind != AcpToolKind.SWITCH_MODE, answer, details, onDetails = { details = !details }.takeIf { call.input != null })
    }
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
            // The agent's title is often the command again, in backticks, or its comment on it.
            val words = listOfNotNull(call.title, call.comment.takeIf { command != null }).map { it.trim() }.distinct()
                .filter { it.isNotEmpty() && it.trim('`').trim() != command?.trim() }.joinToString("\n").ifEmpty { null }
            val diffs = call.content.filterIsInstance<AcpToolContent.Diff>().map { EditPreview.of(it.path, it.oldText, it.newText) }
            val texts = call.content.filterIsInstance<AcpToolContent.Text>().map { it.text.trim() }.filter { it.isNotEmpty() && words?.contains(it) != true && it.trim('`').trim() != command?.trim() }
            // Held against what is drawn, line by line: a change's file may be longer than its changed lines.
            val drawn = listOfNotNull(words) + texts + diffs.flatMap { listOf(it.path) + it.shownTexts() }
            val rows = unsaidArguments(call.fields, drawn, passedOn = true, elsewhere = if (command == null) emptySet() else setOf("command")).rows
            val said = drawn + rows.map { it.value }
            val places = places(call).filter { row -> said.none { row.value in it } }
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

/** "Claude wants to run a command"; "Claude asks" where the kind says nothing of what it does. */
private fun AcpToolKind.asks(): Int = when (this) {
    AcpToolKind.EXECUTE -> R.string.external_permission_run
    AcpToolKind.EDIT -> R.string.external_permission_edit
    AcpToolKind.DELETE -> R.string.external_permission_delete
    AcpToolKind.MOVE -> R.string.external_permission_move
    AcpToolKind.READ -> R.string.external_permission_read
    AcpToolKind.SEARCH -> R.string.external_permission_search
    AcpToolKind.FETCH -> R.string.external_permission_fetch
    AcpToolKind.THINK, AcpToolKind.SWITCH_MODE, AcpToolKind.OTHER -> R.string.external_permission_title
}

/** The option in the agent's words, whatever id it gave it; Locus's own two ([ours]) in the app's. */
@Composable
private fun optionLabel(option: AcpPermissionOption, ours: Boolean): String = when {
    ours && option.id == ExternalAgentSession.ALLOW -> stringResource(R.string.external_permission_allow)
    ours && option.id == ExternalAgentSession.REJECT -> stringResource(R.string.external_permission_deny)
    else -> option.name
}

/**
 * The agent's options as Locus's card has its own: `Allow once | ▾` with the wider allows in the menu, and the refusal
 * beside it. Only for that plain set ([splits]); any other (a plan's choices, which aren't [mayFold]; "always reject"; an
 * option of a kind Locus doesn't know) stands as its own button, stacked, so no choice is out of sight.
 */
@Composable
private fun PermissionAnswers(
    options: List<Pair<AcpPermissionOption, String>>,
    mayFold: Boolean,
    onAnswer: (AcpPermissionOption) -> Unit,
    detailsOpen: Boolean,
    onDetails: (() -> Unit)?,
) {
    val once = options.firstOrNull { it.first.kind == AcpOptionKind.ALLOW_ONCE }
    val reject = options.firstOrNull { it.first.kind == AcpOptionKind.REJECT_ONCE }
    val folds = mayFold && splits(options.map { it.first })
    if (folds && once != null && reject != null) {
        val wider = options.filter { it.first.kind == AcpOptionKind.ALLOW_ALWAYS }
        AnswersLayout(
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
            details = { DetailsButton(detailsOpen, onDetails) },
            deny = { DenyButton(onDeny = { onAnswer(reject.first) }, label = reject.second) },
            allow = {
                LocusSplitButton(
                    once.second, { onAnswer(once.first) }, stringResource(UiR.string.ui_approval_more_choices),
                    items = wider.map { (option, label) -> SplitButtonItem(AnnotatedString(label)) { onAnswer(option) } },
                )
            },
        )
        return
    }
    val primary = once ?: options.firstOrNull { it.first.kind?.allows == true }
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        options.sortedBy { stackOrder(it.first, primary?.first) }.forEach { (option, label) ->
            if (option == primary?.first) {
                Button(onClick = { onAnswer(option) }, modifier = Modifier.fillMaxWidth()) { Text(label) }
            } else {
                OutlinedButton(onClick = { onAnswer(option) }, modifier = Modifier.fillMaxWidth()) { Text(label) }
            }
        }
        DetailsButton(detailsOpen, onDetails)
    }
}

/** Shows or hides the raw input; its place stays where there's none ([onToggle] null), which the answers' layout counts on. */
@Composable
private fun DetailsButton(open: Boolean, onToggle: (() -> Unit)?) {
    Box {
        if (onToggle != null) {
            TextButton(onClick = onToggle, contentPadding = PaddingValues(horizontal = Spacing.sm)) {
                Text(stringResource(if (open) UiR.string.ui_approval_hide_details else UiR.string.ui_approval_details))
            }
        }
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
