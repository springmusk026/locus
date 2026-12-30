package dev.locus.core.ui

import dev.locus.core.designsystem.directedBy
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.designsystem.AccentTile
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.DiffHighlighter
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.accentFor
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.directionShown
import dev.locus.core.model.UnseenText

/*
 * The parts of every approval card: Locus's own ([ApprovalCard]), voice mode's and a coding agent's permission card
 * (docs/design/design-system.md, "Approval cards"). What an approval asks is never cut here: no part has a line limit,
 * and each reason is a text of its own.
 */

/**
 * The card's first stop: who asks or what became of it ([context]), the action ([title]) and [byline]. TalkBack reads it as
 * one, with the card's answers in its Actions menu ([actions]). [tool] picks the icon.
 */
@Composable
fun ApprovalHeader(
    title: String,
    modifier: Modifier = Modifier,
    context: String? = null,
    byline: String? = null,
    tool: String? = null,
    actions: List<CustomAccessibilityAction> = emptyList(),
    tone: Tone = Tone.Caution,
) = StateHeader(
    title,
    tone,
    modifier.semantics(mergeDescendants = true) { if (actions.isNotEmpty()) customActions = actions },
    label = context,
    below = byline,
    icon = tool?.let { accentFor(it).second },
)

/**
 * Everything [request] asks, whole: its [ApprovalHeader], the rest of the action, the command, why it asks, what the
 * safety reviewer made of it, and the call's fields. Used by the approval card and by voice mode.
 */
@Composable
fun ApprovalBody(
    request: ApprovalRequest,
    modifier: Modifier = Modifier,
    context: String? = request.origin?.let { stringResource(R.string.ui_approval_origin_wants, it.label) },
    byline: String? = null,
    actions: List<CustomAccessibilityAction> = emptyList(),
    diffHighlighter: DiffHighlighter? = null,
    tone: Tone = Tone.Caution,
) {
    val resources = LocalResources.current
    val place = remember(request, resources) { placeLine(resources, request) }
    val says = remember(request, resources) { approvalSays(resources, request) }
    val shown = remember(request) { shownTexts(request) }
    Column(modifier.fillMaxWidth()) {
        ApprovalHeader(says.title, context = context, byline = byline, tool = request.toolName, actions = actions, tone = tone)
        if (says.body.isNotBlank()) WholeText(says.body, LocusType.rowSupporting, Modifier.padding(top = Spacing.xs))
        says.command?.let { ApprovalCommand(it, Modifier.padding(top = Spacing.md)) }
        place?.let { SupportingText(it, Modifier.padding(top = Spacing.xs), style = LocusType.rowSupporting) }
        ApprovalReasons(says.reasons + listOfNotNull(request.reviewerNote), shown = shown)
        // The reviewer couldn't help: the Settings page that would fix it ("Choose one in Settings → Helper model & extras").
        request.reviewerFix?.let { fix -> SettingsLink(fix.destination, Modifier.padding(top = Spacing.xs), hint = fix.hint) }
        request.preview?.let { preview -> ApprovalPreviewRows(if (place == null) preview else preview.withoutFolder(), diffHighlighter = diffHighlighter) }
    }
}

/**
 * Why it asks and what to know first, each its own text in the readable caution shade, never cut. The last one warns of
 * characters that can't be seen in [shown], the card's texts as the call has them (they are written out where they stand).
 */
@Composable
fun ApprovalReasons(reasons: List<String>, modifier: Modifier = Modifier, shown: List<String> = emptyList()) {
    val hidden = remember(shown) { shown.any(UnseenText::isIn) }
    if (reasons.isEmpty() && !hidden) return
    Column(modifier.padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        (reasons + listOfNotNull(if (hidden) stringResource(R.string.ui_approval_hidden_written) else null)).forEach { Text(it, style = LocusType.supporting.directedBy(it), color = Locus.colors.onCautionContainer) }
    }
}

/** A command the call runs, whole and as sent: in the code font, selectable. */
@Composable
fun ApprovalCommand(command: String, modifier: Modifier = Modifier) {
    SelectionContainer(modifier) { WholeText(directionShown(command.trimEnd()), LocusType.command) }
}

/**
 * [text] whole. Only one too long to lay out in a card ([WHOLE_TEXT_CHARS], a pasted file) stops there: it says how
 * many characters are left and opens them all, as Details does ([ApprovalArgumentsSheet]).
 */
@Composable
private fun WholeText(text: String, style: TextStyle, modifier: Modifier = Modifier) {
    val shown = remember(text) { shownArguments(text, WHOLE_TEXT_CHARS) }
    var showAll by rememberSaveable(text) { mutableStateOf(false) }
    ShowAllSheet(WholeOf(text).takeIf { showAll }) { showAll = false }
    if (shown.hidden == 0) {
        Text(text, modifier, style = style)
        return
    }
    Column(modifier) {
        Text(shown.shown, style = style)
        HiddenCharacters(shown.hidden) { showAll = true }
    }
}

/** "12,000 more characters not shown." and Show all. */
@Composable
internal fun HiddenCharacters(hidden: Int, onShowAll: () -> Unit) {
    Column {
        SupportingText(pluralStringResource(R.plurals.ui_approval_arguments_hidden, hidden, formatCount(hidden)), Modifier.padding(top = Spacing.xs))
        TextButton(onClick = onShowAll, contentPadding = PaddingValues(horizontal = Spacing.sm)) {
            Text(stringResource(R.string.ui_approval_arguments_show_all))
        }
    }
}

internal const val WHOLE_TEXT_CHARS = 20_000

/** The call's field list ([dev.locus.core.agent.Tool.preview]): label and value, whole; rows reaching other people in caution. */
@Composable
fun ApprovalPreviewRows(preview: ApprovalPreview, modifier: Modifier = Modifier, diffHighlighter: DiffHighlighter? = null) = Column(modifier.fillMaxWidth()) {
    // A memory write is shown in the app's language, with its note in full (docs/design/memory-approval.md).
    preview.memory?.let { MemoryChangeRows(it) }
    // A file tool's change, as the unified diff it would make (docs/design/change-tracking.md).
    preview.diff?.let { diff -> FileDiffRows(diff, highlighter = diffHighlighter) }
    val rows = if (preview.memory == null) preview.allRows else preview.rest
    if (rows.isEmpty()) return@Column
    val resources = LocalResources.current
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm)) {
        rows.forEach { row ->
            // The tool's words (a label, "(no title)") in the app's language; the call's own values as they are.
            PreviewRow(row.labelText?.asString(resources) ?: directionShown(row.label), row.valueText?.asString(resources) ?: directionShown(row.value), row.outward)
        }
    }
}

/** A short value beside its label; a message or other long one under it at full width, where it reads as text. */
@Composable
private fun PreviewRow(label: String, value: String, outward: Boolean) {
    if (value.length <= BESIDE_CHARS && '\n' !in value) {
        KeyValueRow(label, value, dense = true, tone = if (outward) Tone.Caution else null, valueMaxLines = Int.MAX_VALUE)
        return
    }
    Column(Modifier.fillMaxWidth().padding(vertical = Spacing.xs).semantics(mergeDescendants = true) {}) {
        SupportingText(label)
        CompositionLocalProvider(LocalContentColor provides if (outward) Locus.colors.onCautionContainer else LocalContentColor.current) {
            WholeText(value, LocusType.supporting)
        }
    }
}

private const val BESIDE_CHARS = 80
