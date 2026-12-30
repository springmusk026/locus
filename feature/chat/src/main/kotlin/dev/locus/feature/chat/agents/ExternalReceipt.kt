package dev.locus.feature.chat.agents

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentTurnRecord
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.model.CheckEnd
import dev.locus.core.model.TaskOutcome
import dev.locus.feature.chat.ChangeActions
import dev.locus.feature.chat.ChangesCard
import dev.locus.feature.chat.ChatItem
import dev.locus.feature.chat.R
import dev.locus.feature.chat.ResultHead
import dev.locus.feature.chat.ResultRow
import dev.locus.feature.chat.RunResult
import dev.locus.feature.chat.fillsResult
import dev.locus.feature.chat.turnResult

/**
 * How a coding agent's turn went (docs/design/external-agents.md, "After a turn"), in the part Locus's own runs use
 * ([RunResult]): over the files it changed ([TurnChanges]), or one quiet line for a turn that changed none ([TurnLine]).
 * Why a turn failed or stopped is the notice above it.
 */
@Composable
internal fun TurnChanges(row: ExternalRow.Changes, settled: Boolean, actions: ChangeActions) =
    ChangesCard(ChatItem.Changes(row.key, row.turn, row.files), actions, head = row.result?.let { turnHead(it, row.files, settled) })

@Composable
internal fun TurnLine(row: ExternalRow.Receipt) {
    turnHead(row, emptyList(), settled = false)?.let { ResultRow(it, loud = false) }
}

@Composable
private fun turnHead(row: ExternalRow.Receipt, files: List<TrackedChange>, settled: Boolean): ResultHead? {
    val result = turnResult(LocalResources.current, row.record, files, row.checks) ?: return null
    return ResultHead(result, stringResource(R.string.external_receipt_turn, result.line), filled = fillsResult(row.record.outcome, row.current, settled), onOpen = null)
}

/** "3 files changed", "Done in 4m 12s · $0.04"; null while the turn hasn't ended. */
internal fun turnResult(resources: Resources, record: AgentTurnRecord, files: List<TrackedChange>, checks: List<CheckEnd> = emptyList()): RunResult? = record.outcome?.let { outcome ->
    turnResult(resources, outcome, turnOutcomeLabel(resources, outcome), record.durationMs, record.cost?.let { formatCost(it, record.currency) }, files, checks)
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
