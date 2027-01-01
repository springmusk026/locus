package dev.locus.feature.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.Tone
import javax.inject.Inject

/**
 * Whether Android's battery optimisation applies to Locus (docs/design/stay-awake.md). Read only: Locus
 * never asks for the exemption itself (no `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, which Google Play allows
 * only when the app's core function breaks without it); it explains and opens Android's own page.
 */
open class BatteryOptimisation @Inject constructor(@param:ApplicationContext private val context: Context) {
    /** True when Locus is exempt ("Unrestricted", "Not optimised"); null when Android can't say. */
    open fun unrestricted(): Boolean? = runCatching {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrNull()
}

/** Android's battery optimisation list (`ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`); Locus's App info where a phone lacks it. */
internal object BatteryOptimisationPage {
    fun open(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}

/**
 * Settings → Battery & heat → "Battery optimisation": the current state as a chip, what it means for long
 * runs, and a tap to Android's page. [unrestricted] null (not read yet, or Android can't say) shows no chip.
 * Under it the one thing Locus itself decides about long runs: [longRuns] (docs/design/stay-awake.md).
 */
@Composable
internal fun BackgroundRows(unrestricted: Boolean?, longRuns: Boolean, onLongRuns: (Boolean) -> Unit) {
    val context = LocalContext.current
    JoinedList {
        piece {
            ListRow(
                title = stringResource(R.string.settings_battery_optimisation_title),
                modifier = Modifier.setting(Setting.BatteryOptimisation),
                subtitle = stringResource(
                    when (unrestricted) {
                        true -> R.string.settings_battery_optimisation_unrestricted_subtitle
                        false -> R.string.settings_battery_optimisation_optimised_subtitle
                        null -> R.string.settings_battery_optimisation_unknown_subtitle
                    },
                ),
                subtitleMaxLines = Int.MAX_VALUE,
                onClick = { BatteryOptimisationPage.open(context) },
                leading = { IconTile(LocusIcons.Settings) },
                meta = unrestricted?.let { free ->
                    {
                        LocusChip(
                            stringResource(if (free) R.string.settings_battery_optimisation_unrestricted else R.string.settings_battery_optimisation_optimised),
                            modifier = Modifier.padding(top = Spacing.xs),
                            tone = if (free) Tone.Neutral else Tone.Caution,
                        )
                    }
                },
                trailing = { Icon(LocusIcons.OpenExternal, contentDescription = null) },
            )
        }
        piece {
            SwitchRow(
                title = stringResource(R.string.settings_battery_long_title),
                modifier = Modifier.setting(Setting.LongRuns),
                checked = longRuns,
                onCheckedChange = onLongRuns,
                subtitle = stringResource(R.string.settings_battery_long_subtitle),
                icon = LocusIcons.Clock,
            )
        }
    }
}
