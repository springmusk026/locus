package dev.locus

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.SettingsDestination
import dev.locus.core.designsystem.SettingsLinkIn
import dev.locus.core.designsystem.R as DesignR

/** Something Locus has to say once: [message], a way to the settings it names ([destination]), and OK. */
@Composable
internal fun NoticeSheet(title: String, message: String, onDismiss: () -> Unit, destination: SettingsDestination? = null) {
    LocusSheet(title = title, onDismiss = onDismiss) {
        Text(message, style = LocusType.body)
        SettingsLinkIn(message, destination = destination, beforeOpen = onDismiss)
        MainButton(stringResource(DesignR.string.common_ok), onDismiss, Modifier.fillMaxWidth())
    }
}

/** The same about several things, a piece each: files that weren't imported, each with its reason. */
@Composable
internal fun NoticeSheet(title: String, lines: List<String>, onDismiss: () -> Unit) {
    LocusSheet(title = title, onDismiss = onDismiss) {
        JoinedList { lines.forEach { line -> piece { Text(line, Modifier.padding(Spacing.lg), style = LocusType.body) } } }
        MainButton(stringResource(DesignR.string.common_ok), onDismiss, Modifier.fillMaxWidth())
    }
}

/** Asks before saved keys that can't be read are reset; [error] when that didn't work. */
@Composable
internal fun SavedKeysResetSheet(busy: Boolean, error: String?, onReset: () -> Unit, onNotNow: () -> Unit) {
    LocusSheet(title = stringResource(R.string.app_keys_reset_title), onDismiss = onNotNow) {
        Text(stringResource(R.string.app_keys_reset_message), style = LocusType.body)
        if (error != null) {
            StateSurface(Tone.Critical) {
                Text(error, style = LocusType.body)
                // The view model's one error names Diagnostics.
                SettingsLinkIn(error, destination = SettingsDestination.Diagnostics, beforeOpen = onNotNow)
            }
        }
        JoinedButtons(
            quiet = ButtonSpec(stringResource(DesignR.string.common_not_now), onNotNow, enabled = !busy),
            main = ButtonSpec(stringResource(R.string.app_keys_reset_action), onReset, busy = busy, tone = Tone.Critical),
        )
    }
}
