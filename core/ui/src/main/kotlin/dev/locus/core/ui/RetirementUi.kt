package dev.locus.core.ui

import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Tone

/**
 * A caution with [text] (for a model, [dev.locus.core.designsystem.retirementNoticeText]) and a "Switch to
 * [replacementName]" button: the chat's dock, Settings → Models and the helper model (docs/design/model-retirements.md).
 * [onSwitch] is the only thing that changes the model; without it there is no button.
 */
@Composable
fun RetirementWarning(text: String, replacementName: String, onSwitch: (() -> Unit)?, modifier: Modifier = Modifier.fillMaxWidth(), onDismiss: (() -> Unit)? = null) {
    val label = stringResource(dev.locus.core.designsystem.R.string.common_retirement_switch, replacementName)
    val actions: (@Composable RowScope.() -> Unit)? = if (onSwitch == null) null else ({ TextButton(onClick = onSwitch) { Text(label) } })
    Banner(text, Tone.Caution, modifier, actionsBelow = true, onDismiss = onDismiss, actions = actions)
}
