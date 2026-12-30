package dev.locus.feature.library

import dev.locus.core.designsystem.joinSentences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.mcp.McpListing
import dev.locus.core.data.mcp.McpToolPages
import dev.locus.core.data.mcp.PendingTool
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.DiffLine
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

/** The badge on a connector whose server lists tools the user hasn't approved as they are: new to Locus, or changed. */
@Composable
internal fun toolChangesBadge(pending: List<PendingTool>): String? = when {
    pending.isEmpty() -> null
    pending.all { it.change == PendingTool.Change.DUPLICATE } -> stringResource(R.string.library_toolchanges_badge_duplicate)
    pending.any { it.restored } -> stringResource(R.string.library_toolchanges_badge_restored)
    pending.all { it.change == PendingTool.Change.NEW } -> pluralStringResource(R.plurals.library_toolchanges_badge_new, pending.size)
    else -> stringResource(R.string.library_toolchanges_badge_changed)
}

/** One line for the connector's row: what waits and that chats don't get it yet. */
@Composable
internal fun toolChangesSummary(pending: List<PendingTool>): String {
    // A name listed twice is one problem however many copies there are, and approving doesn't clear it.
    val twice = pending.filter { it.change == PendingTool.Change.DUPLICATE }.map { it.name }.distinct().size
    val rest = pending.filter { it.change != PendingTool.Change.DUPLICATE }
    val duplicates = if (twice > 0) pluralStringResource(R.plurals.library_toolchanges_summary_duplicate, twice, twice) else null
    if (rest.isEmpty()) return duplicates.orEmpty()
    return joinSentences(listOfNotNull(approvableSummary(rest), duplicates))
}

@Composable
private fun approvableSummary(pending: List<PendingTool>): String {
    val new = pending.count { it.change == PendingTool.Change.NEW }
    val changed = pending.size - new
    return when {
        pending.any { it.restored } -> pluralStringResource(R.plurals.library_toolchanges_summary_restored, pending.size, pending.size)
        new == 0 -> pluralStringResource(R.plurals.library_toolchanges_summary_changed, changed, changed)
        changed == 0 -> pluralStringResource(R.plurals.library_toolchanges_summary_new, new, new)
        else -> stringResource(
            R.string.library_toolchanges_summary_both,
            pluralStringResource(R.plurals.library_toolchanges_count_changed, changed, changed),
            pluralStringResource(R.plurals.library_toolchanges_count_new, new, new),
        )
    }
}

/** The connector row's banner with Review changes, or Review tools after a restore. */
@Composable
internal fun ToolChangesBanner(pending: List<PendingTool>, onReview: () -> Unit) {
    Banner(toolChangesSummary(pending), Tone.Caution, title = toolChangesBadge(pending)) {
        TextButton(onClick = onReview) { Text(stringResource(if (pending.any { it.restored }) R.string.library_toolchanges_sheet_title_restored else R.string.library_toolchanges_review)) }
    }
}

/**
 * A server's last tool listing stopped before the end of its list ([McpListing.Partial]): Locus read only as many
 * tools as it reads, the server sent the same page again, or a later page failed (with the reason, scrubbed).
 * Gone after a complete listing (docs/design/mcp-connectors.md, "Tool lists in pages").
 */
@Composable
internal fun PartToolListBanner(part: McpListing.Partial) {
    val text = when (part.why) {
        McpListing.Why.TOOL_CAP -> pluralStringResource(R.plurals.library_toollist_cap, part.read, part.read)
        // Not "the first N tools": N is what 50 pages held, not a limit on tools.
        McpListing.Why.PAGE_CAP -> pluralStringResource(
            R.plurals.library_toollist_page_cap,
            part.read,
            part.read,
            McpToolPages.MAX_PAGES,
            java.text.NumberFormat.getIntegerInstance().format(McpToolPages.MAX_TOOLS),
        )
        McpListing.Why.REPEATED_CURSOR -> stringResource(R.string.library_toollist_repeated)
        McpListing.Why.PAGE_FAILED -> stringResource(R.string.library_toollist_failed, part.error.orEmpty())
    }
    Banner(text, if (part.why == McpListing.Why.PAGE_FAILED) Tone.Caution else Tone.Info, title = stringResource(R.string.library_toollist_title))
}

/**
 * What changed in [server]'s tools since the user approved them, as diffs: each tool's description and
 * arguments, the old lines red, the new green. Approve lets new chats use them, and chats
 * already open keep what they had; after a restore it lets every chat use them (docs/design/mcp-connectors.md, "Tool pinning").
 */
@Composable
internal fun McpToolChangesSheet(server: String, pending: List<PendingTool>, onApprove: () -> Unit, onDismiss: () -> Unit) {
    // Approve sits under the diffs, not beside the title: it's read first, then decided.
    // A name listed twice is shown but can't be approved (McpToolPinStore.approve skips it).
    val approvable = pending.count { it.change != PendingTool.Change.DUPLICATE }
    val restored = pending.any { it.restored }
    ConfirmSheet(
        title = stringResource(if (restored) R.string.library_toolchanges_sheet_title_restored else R.string.library_toolchanges_sheet_title),
        message = stringResource(if (restored) R.string.library_toolchanges_sheet_body_restored else R.string.library_toolchanges_sheet_body, server),
        confirmLabel = pluralStringResource(R.plurals.library_toolchanges_approve, approvable.coerceAtLeast(1)),
        dismissLabel = stringResource(R.string.library_action_not_now),
        tone = Tone.Caution,
        confirmEnabled = approvable > 0,
        onConfirm = onApprove,
        onDismiss = onDismiss,
    ) {
        pending.forEach { tool -> ToolChange(tool) }
        SupportingText(stringResource(R.string.library_toolchanges_until_approved))
    }
}

@Composable
private fun ToolChange(tool: PendingTool) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Text(tool.name, Modifier.weight(1f, fill = false), style = LocusType.code)
            LocusChip(
                when (tool.change) {
                    PendingTool.Change.NEW -> stringResource(R.string.library_toolchanges_chip_new)
                    PendingTool.Change.CHANGED -> stringResource(if (tool.onlyHintsChanged) R.string.library_toolchanges_chip_hints_changed else R.string.library_toolchanges_chip_changed)
                    PendingTool.Change.REVIEW -> stringResource(R.string.library_toolchanges_chip_check_again)
                    PendingTool.Change.DUPLICATE -> stringResource(R.string.library_toolchanges_chip_duplicate)
                },
                tone = if (tool.change == PendingTool.Change.NEW) Tone.Brand else Tone.Caution,
            )
        }
        if (tool.change == PendingTool.Change.REVIEW) {
            SupportingText(stringResource(if (tool.restored) R.string.library_toolchanges_restored else R.string.library_toolchanges_record_changed))
        }
        if (tool.change == PendingTool.Change.DUPLICATE) {
            SupportingText(stringResource(R.string.library_toolchanges_duplicate))
        }
        if (tool.onlyHintsChanged) {
            SupportingText(stringResource(R.string.library_toolchanges_only_hints))
        }
        tool.hiddenInDescription.takeIf { it > 0 }?.let { n ->
            Text(
                pluralStringResource(R.plurals.library_toolchanges_hidden_characters, n, n),
                style = LocusType.supporting,
                color = Locus.colors.onCautionContainer,
            )
        }
        val resources = LocalResources.current
        val moreLines = { n: Int -> resources.getQuantityString(R.plurals.library_toolchanges_more_lines, n, n) }
        val description = compactDiff(tool.descriptionDiff(), more = moreLines)
        if (description.isNotEmpty()) DiffBlock(stringResource(R.string.library_toolchanges_diff_description), description)
        val schema = compactDiff(tool.schemaDiff(), more = moreLines)
        if (schema.isNotEmpty()) DiffBlock(stringResource(R.string.library_toolchanges_diff_arguments), schema)
    }
}

@Composable
private fun DiffBlock(label: String, lines: List<String>) {
    SupportingText(label)
    CodeSurface(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = Spacing.xs)) {
            lines.forEach { DiffLine(it) }
        }
    }
}

/**
 * [lines] ("+ ", "- ", "  " diff lines) with unchanged runs cut to [context] lines around each change,
 * and at most [max] lines in all. A new tool (every line added) is shown whole up to [max]. [more] words
 * the "… N more lines" line for the N lines cut.
 */
internal fun compactDiff(lines: List<String>, context: Int = 1, max: Int = 60, more: (Int) -> String): List<String> {
    if (lines.none { it.startsWith("+") || it.startsWith("-") }) return emptyList()
    val changed = lines.indices.filter { lines[it][0] == '+' || lines[it][0] == '-' }
    val keep = changed.flatMap { (it - context)..(it + context) }.filter { it in lines.indices }.toSortedSet()
    val out = mutableListOf<String>()
    var last = -1
    for (i in keep) {
        if (last >= 0 && i > last + 1) out += "  …"
        out += lines[i]
        last = i
    }
    if (out.size <= max) return out
    return out.take(max) + "  ${more(out.size - max)}"
}
