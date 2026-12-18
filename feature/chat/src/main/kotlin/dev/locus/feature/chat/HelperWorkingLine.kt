package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ShimmerText
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WorkingMark

/**
 * A working helper's live step at the end of its transcript, with Steer and Stop. The step gives way
 * and the buttons wrap under it when they don't fit beside it (a large font, a long step), so neither
 * breaks a letter a line.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HelperWorkingLine(step: String, onSteer: () -> Unit, onStop: () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(vertical = Spacing.xs),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            WorkingMark()
            ShimmerText(step, Modifier.weight(1f, fill = false).padding(start = Spacing.sm), style = LocusType.supporting)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onSteer) { Text(stringResource(R.string.chat_helper_steer)) }
            TextButton(onClick = onStop) { Text(stringResource(R.string.chat_helper_stop)) }
        }
    }
}
