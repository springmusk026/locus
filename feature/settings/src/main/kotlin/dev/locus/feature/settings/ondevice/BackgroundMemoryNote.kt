package dev.locus.feature.settings.ondevice

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Tone
import dev.locus.core.ondevice.MemoryGate
import dev.locus.core.ondevice.gguf.BackgroundMemoryWarning
import dev.locus.feature.settings.R

/*
 * The note that a GGUF model goes over Google Play's background memory limit on this phone (#658): caution, never a
 * block, beside the memory warnings on the on-device screens and in the Models picker.
 */

/** The note in the app's language, with the figures written as the memory warnings beside it write them ([MemoryGate.gb]). */
internal fun BackgroundMemoryWarning.text(resources: Resources): String =
    resources.getString(R.string.settings_ondevice_background_memory, usesGb, limitGb)

/** [warning] as shown next to a model of this [fit]: not for one that is too large, which is refused anyway. */
internal fun backgroundNote(fit: Fit, warning: BackgroundMemoryWarning?): BackgroundMemoryWarning? = warning.takeIf { fit != Fit.TooLarge }

/** The note as a caution banner; [titled] when no memory warning above it already has a title. */
@Composable
internal fun BackgroundMemoryBanner(note: BackgroundMemoryWarning, titled: Boolean, modifier: Modifier = Modifier) {
    Banner(
        text = note.text(LocalResources.current),
        tone = Tone.Caution,
        title = if (titled) stringResource(R.string.settings_ondevice_background_memory_title) else null,
        modifier = modifier,
    )
}
