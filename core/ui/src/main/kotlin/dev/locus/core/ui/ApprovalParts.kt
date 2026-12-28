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
 * The card's first stop: who asks or what became of it ([context], small), the action ([title], bold) and [byline].
 * TalkBack reads it as one, with the card's answers in its Actions menu ([actions]). [tool] draws its tile, except at
 * a large font, where the words get the tile's width.
 */
@Composable
fun ApprovalHeader(
    title: String,
    modifier: Modifier = Modifier,
    context: String? = null,
    byline: String? = null,
    tool: String? = null,
    actions: List<CustomAccessibilityAction> = emptyList(),
) {
    val tile = tool != null && !largeFont()
    // Centred on a title of one line; a taller one starts level with the tile.
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        if (tile) {
            val (accent, icon) = accentFor(tool.orEmpty())
            AccentTile(accent, icon, size = IconSize.tileSmall)
        }
        Column(
            Modifier.weight(1f)
                .then(if (tile) Modifier.padding(start = Spacing.md).defaultMinSize(minHeight = IconSize.tileSmall) else Modifier)
                .semantics(mergeDescendants = true) { if (actions.isNotEmpty()) customActions = actions },
            verticalArrangement = Arrangement.Center,
        ) {
            context?.let { SupportingText(it, style = LocusType.rowSupporting) }
            Text(title, style = LocusType.cardTitle)
            byline?.let { SupportingText(it, style = LocusType.rowSupporting) }
        }
    }
}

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
) {
    val resources = LocalResources.current
    val says = remember(request, resources) { approvalSays(resources, request) }
    val shown = remember(request) { shownTexts(request) }
    Column(modifier.fillMaxWidth()) {
        ApprovalHeader(says.title, context = context, byline = byline, tool = request.toolName, actions = actions)
        if (says.body.isNotBlank()) WholeText(says.body, LocusType.rowSupporting, Modifier.padding(top = Spacing.xs))
        says.command?.let { ApprovalCommand(it, Modifier.padding(top = Spacing.sm)) }
        ApprovalReasons(says.reasons + listOfNotNull(request.reviewerNote), shown = shown)
        // The reviewer couldn't help: the Settings page that would fix it ("Choose one in Settings → Helper model & extras").
        request.reviewerFix?.let { fix -> SettingsLink(fix.destination, Modifier.padding(top = Spacing.xs), hint = fix.hint) }
        request.preview?.let { preview -> ApprovalPreviewRows(preview, diffHighlighter = diffHighlighter) }
    }
}

/**
 * Scrolls a card into view so that it's read from its first line: whole where it fits, else its start at the top. (A
 * card taller than its room would otherwise stop at whichever end is nearer.) Each step waits a frame: a request
 * made before the card is laid out goes nowhere.
 */
internal suspend fun BringIntoViewRequester.bringStartIntoView() {
    withFrameNanos {}
    bringIntoView()
    withFrameNanos {}
    bringIntoView(Rect(0f, 0f, 1f, 1f))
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

/** A command the call runs, whole and as sent: mono on the code surface, selectable. */
@Composable
fun ApprovalCommand(command: String, modifier: Modifier = Modifier) {
    CodeSurface(modifier.fillMaxWidth()) {
        SelectionContainer {
            WholeText(directionShown(command.trimEnd()), LocusType.code, Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs))
        }
    }
}

/**
 * [text] whole. Only one too long to lay out in a card ([WHOLE_TEXT_CHARS], a pasted file) stops there: it says how
 * many characters are left and opens them all, as Details does ([ApprovalArgumentsSheet]).
 */
@Composable
private fun WholeText(text: String, style: TextStyle, modifier: Modifier = Modifier) {
    val shown = remember(text) { shownArguments(text, WHOLE_TEXT_CHARS) }
    if (shown.hidden == 0) {
        Text(text, modifier, style = style)
        return
    }
    var showAll by rememberSaveable(text) { mutableStateOf(false) }
    Column(modifier) {
        Text(shown.shown, style = style)
        HiddenCharacters(shown.hidden) { showAll = true }
    }
    if (showAll) ApprovalArgumentsSheet(null, text, onDismiss = { showAll = false })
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

/**
 * Deny: a tap denies at once; with [onDenyWithReason], a long press opens the reason sheet (TalkBack
 * offers it as the button's long-press action). Drawn as Material's outlined button, which has no long
 * press of its own: the same shape, outline, colour, text style, padding and 48dp target.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun DenyButton(onDeny: () -> Unit, modifier: Modifier = Modifier, onDenyWithReason: (() -> Unit)? = null, label: String = stringResource(R.string.ui_approval_deny)) {
    if (onDenyWithReason == null) {
        OutlinedButton(onClick = onDeny, modifier = modifier) { Text(label) }
        return
    }
    val longLabel = stringResource(R.string.ui_approval_deny_reason)
    androidx.compose.material3.Surface(
        modifier = modifier.minimumInteractiveComponentSize(),
        shape = ButtonDefaults.outlinedShape,
        color = Color.Transparent,
        contentColor = ButtonDefaults.outlinedButtonColors().contentColor,
        border = ButtonDefaults.outlinedButtonBorder(enabled = true),
    ) {
        Row(
            Modifier
                .combinedClickable(role = Role.Button, onLongClickLabel = longLabel, onLongClick = onDenyWithReason, onClick = onDeny)
                .defaultMinSize(minWidth = ButtonDefaults.MinWidth, minHeight = ButtonDefaults.MinHeight)
                .padding(ButtonDefaults.ContentPadding),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProvideTextStyle(LocusType.label) { Text(label) }
        }
    }
}
