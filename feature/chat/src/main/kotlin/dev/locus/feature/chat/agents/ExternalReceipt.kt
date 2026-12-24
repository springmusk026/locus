package dev.locus.feature.chat.agents

import android.content.res.Resources
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.color
import dev.locus.core.model.TaskOutcome
import dev.locus.feature.chat.R
import dev.locus.feature.chat.durationInWords
import dev.locus.feature.chat.receiptTone

/**
 * A coding-agent turn's receipt (docs/design/external-agents.md, "After a turn"), one quiet line under the turn: how
 * it ended, how long it took, the files it changed and what the agent said it cost ("Done · 4m 12s · 3 files ·
 * $0.04"). Why a turn failed or stopped is the notice above it; this line only sums the turn up.
 */
@Composable
internal fun TurnReceiptLine(row: ExternalRow.Receipt, modifier: Modifier = Modifier) {
    val outcome = row.record.outcome ?: return
    val summary = turnSummary(LocalResources.current, row)
    val label = stringResource(R.string.external_receipt_turn, summary)
    Row(
        modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            when (outcome) {
                TaskOutcome.DONE -> LocusIcons.Check
                TaskOutcome.FAILED -> LocusIcons.Close
                else -> LocusIcons.Stop
            },
            contentDescription = null,
            tint = receiptTone(outcome).color(),
            modifier = Modifier.size(IconSize.small),
        )
        SupportingText(summary, Modifier.weight(1f).padding(start = Spacing.sm), maxLines = 2)
    }
}

/** "Done · 4m 12s · 3 files · $0.04": the receipt line's words, in the user's language. */
internal fun turnSummary(resources: Resources, row: ExternalRow.Receipt): String {
    val r = row.record
    return listOfNotNull(
        r.outcome?.let { turnOutcomeLabel(resources, it) },
        r.durationMs?.let { durationInWords(resources, it) },
        row.files.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_receipt_summary_files, it, it) },
        r.cost?.let { formatCost(it, r.currency) },
    ).joinToString(" · ")
}

/** How a turn ended, in the words Locus's own receipts use; a refusal is the agent's. */
internal fun turnOutcomeLabel(resources: Resources, outcome: TaskOutcome): String = resources.getString(
    when (outcome) {
        TaskOutcome.DONE -> R.string.chat_receipt_outcome_done
        TaskOutcome.STOPPED -> R.string.chat_receipt_outcome_stopped_by_you
        TaskOutcome.FAILED -> R.string.chat_receipt_outcome_failed_label
        TaskOutcome.REFUSED -> R.string.external_receipt_refused
        TaskOutcome.STEP_LIMIT -> R.string.chat_receipt_outcome_step_limit
        TaskOutcome.BUDGET -> R.string.chat_receipt_outcome_budget
        TaskOutcome.INTERRUPTED, TaskOutcome.TOOL_LOOP -> R.string.chat_receipt_outcome_interrupted
        // Locus's own runs park; an agent's turn waits for its answer itself, so no turn is stored with this.
        TaskOutcome.PARKED -> R.string.chat_receipt_outcome_parked_before
    },
)
