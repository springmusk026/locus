package dev.locus.feature.chat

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
import dev.locus.core.designsystem.SideOrBelow
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WorkingMark

/**
 * A working helper's live step at the end of its transcript, with Steer and Stop. The buttons stay
 * beside the step while the step keeps at least [STEP_SHARE] of the width (the step is cut to fit), and
 * go under it otherwise (a large font): whether they wrap depends on the buttons, not on the step's text,
 * so they don't jump between lines as the step changes.
 */
@Composable
internal fun HelperWorkingLine(step: String, onSteer: () -> Unit, onStop: () -> Unit) {
    SideOrBelow(
        Modifier.fillMaxWidth().padding(vertical = Spacing.xs),
        mainShare = STEP_SHARE,
        main = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                WorkingMark()
                ShimmerText(step, Modifier.padding(start = Spacing.sm), style = LocusType.supporting, maxLines = 1)
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onSteer) { Text(stringResource(R.string.chat_helper_steer)) }
            TextButton(onClick = onStop) { Text(stringResource(R.string.chat_helper_stop)) }
        }
    }
}

private const val STEP_SHARE = 0.4f
