package dev.locus.feature.library

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.joinSentences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.mcp.McpListing
import dev.locus.core.data.mcp.McpToolPages
import dev.locus.core.data.mcp.PendingTool
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.DiffLine
import dev.locus.core.designsystem.Locus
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

/** What the button that opens the review says: a restore's tools are looked at whole, not for what changed. */
internal fun toolReviewAction(pending: List<PendingTool>): Int =
    if (pending.any { it.restored }) R.string.library_toolchanges_sheet_title_restored else R.string.library_toolchanges_review

/** What waits in a server's tools, first in its details, with the way to the review. */
@Composable
internal fun ToolChangesBanner(pending: List<PendingTool>, onReview: () -> Unit) = Notice(toolChangesSummary(pending), Tone.Caution, title = toolChangesBadge(pending)) {
    MainButton(stringResource(toolReviewAction(pending)), onReview, Modifier.fillMaxWidth().padding(top = Spacing.sm))
}

/**
 * A server's last tool listing stopped before the end of its list ([McpListing.Partial]): Locus read only as many
 * tools as it reads, the server sent the same page again, or a later page failed (with the reason, scrubbed).
 * Gone after a complete listing (docs/design/mcp-connectors.md, "Tool lists in pages").
 */
@Composable
internal fun PartToolListBanner(part: McpListing.Partial, onCheckAgain: (onDone: () -> Unit) -> Unit = {}) {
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
    val failed = part.why == McpListing.Why.PAGE_FAILED
    var checking by remember { mutableStateOf(false) }
    Notice(text, if (failed) Tone.Caution else Tone.Neutral, title = stringResource(R.string.library_toollist_title)) {
        if (failed) MainButton(stringResource(R.string.library_action_try_again), { checking = true; onCheckAgain { checking = false } }, Modifier.fillMaxWidth().padding(top = Spacing.sm), busy = checking)
    }
}

/**
 * What changed in [server]'s tools since the user approved them: each tool's description and arguments whole, the old lines
 * red, the new green, and nothing left out however long it is. Approve sits after the last of them. It lets new chats use the
 * tools, and chats already open keep what they had; after a restore it lets every chat use them (docs/design/mcp-connectors.md, "Tool pinning").
 * [changed]: the server listed other tools while these were read, so nothing was approved and [pending] is the new list.
 */
@Composable
internal fun McpToolChangesSheet(server: String, pending: List<PendingTool>, onApprove: () -> Unit, onDismiss: () -> Unit, changed: Boolean = false) {
    // A name listed twice is shown but can't be approved (McpToolPinStore.approve skips it).
    val approvable = pending.count { it.change != PendingTool.Change.DUPLICATE }
    val restored = pending.any { it.restored }
    LocusSheet(
        title = stringResource(if (restored) R.string.library_toolchanges_sheet_title_restored else R.string.library_toolchanges_sheet_title),
        subtitle = stringResource(if (restored) R.string.library_toolchanges_sheet_body_restored else R.string.library_toolchanges_sheet_body, server),
        onDismiss = onDismiss,
    ) {
        JoinedList { pending.forEach { tool -> piece { ToolChange(tool) } } }
        SupportingText(stringResource(R.string.library_toolchanges_until_approved))
        if (changed) Notice(stringResource(R.string.library_toolchanges_newer_body), Tone.Caution, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, title = stringResource(R.string.library_toolchanges_newer_title))
        ReviewButtons(
            onReject = onDismiss, onApprove = onApprove, reject = stringResource(R.string.library_action_not_now),
            approve = pluralStringResource(R.plurals.library_toolchanges_approve, approvable.coerceAtLeast(1)), approveEnabled = approvable > 0,
        )
    }
}

/** One tool: its name, what happened to it, what to know about that, then its texts in full. */
@Composable
private fun ToolChange(tool: PendingTool) = Column(Modifier.fillMaxWidth().padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
    Column {
        Text(stringResource(changeLabel(tool)), style = LocusType.label, color = Locus.colors.run { if (tool.change == PendingTool.Change.NEW) onLiveContainer else onCautionContainer })
        Text(tool.name, Modifier.semantics { heading() }, style = LocusType.code)
    }
    toolNotes(tool).forEach { SupportingText(it) }
    tool.hiddenInDescription.takeIf { it > 0 }?.let { n ->
        Text(pluralStringResource(R.plurals.library_toolchanges_hidden_characters, n, n), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
    }
    DiffBlock(stringResource(R.string.library_toolchanges_diff_description), tool.descriptionDiff())
    DiffBlock(stringResource(R.string.library_toolchanges_diff_arguments), tool.schemaDiff())
}

private fun changeLabel(tool: PendingTool): Int = when (tool.change) {
    PendingTool.Change.NEW -> R.string.library_toolchanges_chip_new
    PendingTool.Change.CHANGED -> if (tool.onlyHintsChanged) R.string.library_toolchanges_chip_hints_changed else R.string.library_toolchanges_chip_changed
    PendingTool.Change.REVIEW -> R.string.library_toolchanges_chip_check_again
    PendingTool.Change.DUPLICATE -> R.string.library_toolchanges_chip_duplicate
}

/** What to know about a tool's change before reading it. */
@Composable
private fun toolNotes(tool: PendingTool): List<String> = listOfNotNull(
    R.string.library_toolchanges_restored.takeIf { tool.change == PendingTool.Change.REVIEW && tool.restored },
    R.string.library_toolchanges_record_changed.takeIf { tool.change == PendingTool.Change.REVIEW && !tool.restored },
    R.string.library_toolchanges_duplicate.takeIf { tool.change == PendingTool.Change.DUPLICATE },
    R.string.library_toolchanges_only_hints.takeIf { tool.onlyHintsChanged },
).map { stringResource(it) }

/** Every line of a text, whether it changed or stayed: Approve covers all of it. */
@Composable
private fun DiffBlock(label: String, lines: List<String>) {
    if (lines.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        SupportingText(label)
        CodeSurface(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = Spacing.xs)) { lines.forEach { DiffLine(it) } }
        }
    }
}
