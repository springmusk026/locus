package dev.locus.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.FileDiff
import dev.locus.core.designsystem.DiffHighlighter
import dev.locus.core.designsystem.DiffLine
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.diff
import dev.locus.core.designsystem.diffLines
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.rememberDiffCode

/**
 * What a write_file, edit_file or multi_edit call would do to its file ([FileDiff]), on the approval card:
 * the line counts, then the unified diff in the changes sheet's colours, with line numbers and, where the
 * screen passes a [highlighter], syntax colours, scrolling in place past
 * [Sizes.inlineScroll]. The card draws the first [FileDiff.MAX_LINES] lines, each up to [FileDiff.MAX_LINE_CHARS]
 * characters; past either, a note counts the changed lines left and Show all opens the whole change. Without a diff, one line says why: the
 * edit wouldn't match (caution), nothing would change, or the file is binary, too large or can't be read.
 */
@Composable
fun FileDiffRows(diff: FileDiff, modifier: Modifier = Modifier, highlighter: DiffHighlighter? = null) {
    Column(modifier.fillMaxWidth().padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        when {
            diff.state == FileDiff.State.NO_MATCH -> Text(
                diff.failedEdit?.let { stringResource(R.string.ui_approval_diff_no_match_edit, it, diff.edits) } ?: stringResource(R.string.ui_approval_diff_no_match),
                style = LocusType.rowSupporting,
                color = Locus.colors.onCautionContainer,
            )
            diff.lines.isEmpty() -> SupportingText(stringResource(noDiffText(diff.state)), style = LocusType.rowSupporting)
            else -> DiffBody(diff, highlighter)
        }
    }
}

/** A diff with lines: the counts, a lenient-match note, the lines, then what's past the cap and hidden characters. */
@Composable
private fun DiffBody(diff: FileDiff, highlighter: DiffHighlighter?) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
    if (diff.state == FileDiff.State.NEW_FILE) {
        SupportingText(pluralStringResource(R.plurals.ui_approval_diff_new_file, diff.added, formatLines(diff.added)), style = LocusType.rowSupporting)
    } else {
        // Signs and digits, as the changes card writes them.
        val added = "+" + formatLines(diff.added)
        val removed = "−" + formatLines(diff.removed)
        Row {
            if (diff.added > 0) Text(added, style = LocusType.path, color = Locus.diff.added, modifier = Modifier.padding(end = Spacing.sm))
            if (diff.removed > 0) Text(removed, style = LocusType.path, color = Locus.diff.removed)
        }
    }
    if (diff.loose) Text(stringResource(R.string.ui_approval_diff_loose), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
    // The changes sheet's lines, wrapped; as tall as the card allows, then it scrolls. On the page's colour, whatever card it
    // stands on: its tints and small text are made for that.
    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.heightIn(max = Sizes.inlineScroll)
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill))
                .verticalScroll(rememberScrollState()),
        ) {
            val shown = remember(diff.lines) { diffLines(diff.lines.take(FileDiff.MAX_LINES).map { directionShown(startOfLine(it)) }) }
            val code = rememberDiffCode(shown, diff.path, highlighter)
            shown.lines.forEachIndexed { i, line ->
                DiffLine(line, kind = shown.kinds[i], numbers = shown.numbers[i], digits = shown.digits, code = code.getOrNull(i))
            }
        }
    }
    if (diff.moreChanged > 0) {
        SupportingText(pluralStringResource(R.plurals.ui_approval_diff_more, diff.moreChanged, formatLines(diff.moreChanged)), style = LocusType.rowSupporting)
    }
    WholeDiff(diff)
    if (diff.hiddenChars > 0) {
        Text(pluralStringResource(R.plurals.ui_approval_diff_hidden, diff.hiddenChars, formatLines(diff.hiddenChars)), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
    }
}

/** Show all, where the card has room for only a part of [diff]: its lines whole, in the sheet of a call's arguments. */
@Composable
private fun WholeDiff(diff: FileDiff) {
    // Closed again for another change, also one of the same file.
    var open by rememberSaveable(diff) { mutableStateOf(false) }
    ShowAllSheet(remember(diff, open) { if (open) WholeOf(diff.lines.joinToString("\n"), title = directionShown(diff.path)) else null }) { open = false }
    if (diff.lines.size <= FileDiff.MAX_LINES && diff.lines.all { it.length <= FileDiff.MAX_LINE_CHARS }) return
    TextButton(onClick = { open = true }, contentPadding = PaddingValues(horizontal = Spacing.sm)) {
        Text(stringResource(R.string.ui_approval_arguments_show_all))
    }
}

private fun startOfLine(line: String): String = if (line.length > FileDiff.MAX_LINE_CHARS) line.take(FileDiff.MAX_LINE_CHARS) + "…" else line

/** Why a call has no lines to show. */
private fun noDiffText(state: FileDiff.State): Int = when (state) {
    FileDiff.State.NEW_FILE -> R.string.ui_approval_diff_empty_file
    FileDiff.State.BINARY -> R.string.ui_approval_diff_binary
    FileDiff.State.TOO_LARGE -> R.string.ui_approval_diff_too_large
    FileDiff.State.UNREADABLE -> R.string.ui_approval_diff_unreadable
    FileDiff.State.NO_MATCH, FileDiff.State.NO_CHANGE, FileDiff.State.CHANGE -> R.string.ui_approval_diff_no_change
}

/** A line count in the user's locale's digits and grouping. */
private fun formatLines(n: Int): String = java.text.NumberFormat.getIntegerInstance().format(n)
