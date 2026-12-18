package dev.locus.core.ui

import java.math.RoundingMode
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.ondevice.OnDeviceCatalog
import dev.locus.core.ondevice.OnDeviceModel
import dev.locus.core.ondevice.RamWarning
import java.text.NumberFormat

/*
 * The on-device catalogue's words in the app's language, for onboarding and Settings → Models
 * (docs/design/localization.md, "Text from the engine"). core/ondevice keeps the English, which logs and
 * load errors use; a model without a resource here shows its English.
 */

/** Each catalogue model's description, by id. */
internal val ON_DEVICE_DESCRIPTION: Map<String, Int> = mapOf(
    "gemma-4-e2b" to R.string.ui_ondevice_desc_gemma_4_e2b,
    "gemma-4-e4b" to R.string.ui_ondevice_desc_gemma_4_e4b,
)

/** [OnDeviceModel.description] in the app's language. */
fun OnDeviceModel.descriptionText(r: Resources): String = ON_DEVICE_DESCRIPTION[id]?.let(r::getString) ?: description

@Composable
@ReadOnlyComposable
fun OnDeviceModel.descriptionText(): String = descriptionText(LocalResources.current)

/** A description shown as text only: a catalogue model's ([OnDeviceModel.description]) is worded, any other as it is. */
fun onDeviceDescriptionText(r: Resources, description: String): String =
    OnDeviceCatalog.models.firstOrNull { it.description == description }?.descriptionText(r) ?: description

/** The memory warning before a download or load ([RamWarning.english]), with the number written the language's way. */
fun RamWarning.text(r: Resources, modelName: String): String = when (this) {
    is RamWarning.BelowMinimum -> r.getString(R.string.ui_ondevice_ram_below, gigabytes(r, deviceGb), modelName, minimumGb)
    RamWarning.LowNow -> r.getString(R.string.ui_ondevice_ram_low, modelName)
}

/** "7.5", "7,5", "12": one decimal, dropped when it is zero ([dev.locus.core.ondevice.MemoryGate.gb]). */
private fun gigabytes(r: Resources, value: Double): String =
    NumberFormat.getNumberInstance(r.configuration.locales[0]).apply {
        maximumFractionDigits = 1
        isGroupingUsed = false
        roundingMode = RoundingMode.HALF_UP
    }.format(value)
