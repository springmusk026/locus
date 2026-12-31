package dev.locus.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.agent.ReviewerBlock
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SideOrBelow
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.container
import dev.locus.core.ui.pressedOnceStill
import dev.locus.core.ui.rememberStillCard
import dev.locus.core.ui.standsStill

/**
 * Calls the safety reviewer blocked, as small non-modal chips above the composer: what was stopped
 * and why, with "Run anyway" (runs exactly that call) and dismiss. The agent has already been told
 * and carries on; these never hold up the chat.
 */
@Composable
internal fun ReviewerBlockChips(
    blocks: List<ReviewerBlock>,
    onRunAnyway: (String) -> Unit,
    onDismiss: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (blocks.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        // The latest two, and every one the task ended before it finished, so the user can still run it (#821). Older
        // ones are still in Activity.
        blocks.filterIndexed { i, block -> block.interruption != null || i >= blocks.size - 2 }.forEach { block -> key(block.callId) {
            val still = rememberStillCard(block.callId)
            // The whole sentence is read; the actions sit beside it while it keeps most of the width, under it otherwise.
            SideOrBelow(
                Modifier.fillMaxWidth().standsStill(still)
                    .background(Tone.Caution.container(), MaterialTheme.shapes.small)
                    .padding(start = Spacing.md),
                gap = Spacing.xs,
                main = {
                    Column(Modifier.padding(top = Spacing.sm, bottom = Spacing.sm, end = Spacing.md)) {
                        Text(
                            stringResource(R.string.chat_reviewer_blocked, dev.locus.core.designsystem.localizedApprovalSummary(block.summary, block.summaryText), block.reason),
                            style = LocusType.supporting,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        // Chosen to run, but the task ended first: say whether it may have done part of its work.
                        block.interruption?.takeIf { !block.queued }?.let { how ->
                            val line = if (how == ReviewerBlock.Interruption.CUT_OFF) R.string.chat_reviewer_cut_off else R.string.chat_reviewer_not_run
                            Text(stringResource(line), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
                        }
                    }
                },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (block.queued) {
                        Text(stringResource(R.string.chat_reviewer_queued), Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.sm), style = LocusType.chip, color = Locus.colors.onCautionContainer)
                    } else {
                        TextButton(onClick = { still.answer { onRunAnyway(block.callId) } }, Modifier.pressedOnceStill(still), contentPadding = PaddingValues(horizontal = Spacing.sm)) { Text(stringResource(R.string.chat_reviewer_run_anyway)) }
                        IconButton(onClick = { onDismiss(block.callId) }) {
                            Icon(LocusIcons.Close, contentDescription = stringResource(R.string.chat_reviewer_dismiss), modifier = Modifier.size(IconSize.small))
                        }
                    }
                }
            }
        } }
    }
}
