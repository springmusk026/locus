package dev.locus.feature.chat

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Tone

/**
 * An on-device model that is loaded but has shown nothing for a long time (docs/design/ondevice-silence.md). It may
 * be reading the chat or writing a long step, so nothing is stopped: the user waits, stops it, or picks another model,
 * which stops it too.
 */
@Composable
internal fun ModelSilentBanner(onStop: () -> Unit, onSwitchModel: () -> Unit, modifier: Modifier = Modifier) {
    Banner(stringResource(R.string.chat_silent_body), Tone.Caution, modifier, title = stringResource(R.string.chat_silent_title), actionsBelow = true) {
        TextButton(onClick = onSwitchModel) { Text(stringResource(R.string.chat_screen_switch_model)) }
        TextButton(onClick = onStop) { Text(stringResource(R.string.chat_screen_stop)) }
    }
}
