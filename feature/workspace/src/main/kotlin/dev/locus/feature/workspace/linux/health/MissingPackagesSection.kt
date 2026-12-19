package dev.locus.feature.workspace.linux.health

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.linux.MissingPackage
import dev.locus.core.data.linux.ReinstallFailure
import dev.locus.core.data.linux.ReinstallProblem
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SideOrBelow
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.workspace.R
import dev.locus.feature.workspace.linux.asString

/**
 * Above the installed list (docs/design/linux-setup.md, "Updates keep your home"): packages recorded as
 * the user's own that aren't installed, each with why the last try failed and Reinstall, and Reinstall
 * all. While a reinstall runs, its progress and a busy row for each package still to go; when Alpine's
 * servers couldn't be reached, why, with Try again. Nothing is shown when nothing is missing.
 */
@Composable
internal fun MissingPackagesSection(missing: MissingState, onReinstall: (String) -> Unit, onReinstallAll: () -> Unit, modifier: Modifier = Modifier) {
    if (missing.packages.isEmpty()) return
    val idle = !missing.running && !missing.blocked
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        SectionLabel(pluralStringResource(R.plurals.workspace_packages_missing_title, missing.packages.size, missing.packages.size))
        // As the update check's button beside its note: on the card's edge, under the note when it'd squeeze it.
        SideOrBelow(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg), main = {
            SupportingText(stringResource(if (missing.blocked) R.string.workspace_packages_busy_note else R.string.workspace_packages_missing_note))
        }) {
            if (missing.packages.size > 1) {
                OutlinedButton(onClick = onReinstallAll, enabled = idle, modifier = Modifier.heightIn(min = Sizes.touchTarget)) {
                    Text(stringResource(R.string.workspace_packages_reinstall_all))
                }
            }
        }
        missing.phase?.takeIf { missing.running }?.let { phase ->
            val text = phase.asString()
            Column(Modifier.padding(horizontal = Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                SupportingText(text, style = LocusType.rowSupporting)
                Meter(missing.progress, tone = Tone.Live, size = MeterSize.Small, contentDescription = text)
            }
        }
        missing.run?.error?.takeIf { !missing.running }?.let { error ->
            Banner(
                stringResource(R.string.workspace_packages_missing_offline, error.asString()),
                Tone.Caution,
                Modifier.padding(horizontal = Spacing.lg),
                title = stringResource(R.string.workspace_packages_missing_offline_title),
                actionsBelow = true,
            ) {
                TextButton(onClick = onReinstallAll, enabled = idle) { Text(stringResource(R.string.workspace_packages_try_again)) }
            }
        }
        CardGroup(Modifier.padding(horizontal = Spacing.lg)) {
            missing.packages.forEachIndexed { i, p ->
                if (i > 0) GroupDivider()
                MissingRow(p, missing, idle, onReinstall)
            }
        }
    }
}

@Composable
private fun MissingRow(p: MissingPackage, missing: MissingState, idle: Boolean, onReinstall: (String) -> Unit) {
    val busy = missing.run?.busy(p.name) == true
    val failure = p.failure
    ListRow(
        title = p.name,
        subtitle = when {
            busy -> stringResource(R.string.workspace_packages_missing_installing)
            failure != null -> reason(failure, missing.release)
            else -> stringResource(R.string.workspace_packages_missing_not_installed)
        },
        subtitleMaxLines = MAX_REASON_LINES,
        trailing = {
            if (busy) {
                InlineSpinner(contentDescription = stringResource(R.string.workspace_packages_missing_installing_description, p.name))
            } else {
                val description = stringResource(R.string.workspace_packages_reinstall_description, p.name)
                TextButton(
                    onClick = { onReinstall(p.name) },
                    enabled = idle,
                    modifier = Modifier.heightIn(min = Sizes.touchTarget).semantics { contentDescription = description },
                ) { Text(stringResource(R.string.workspace_packages_reinstall)) }
            }
        },
    )
}

/** Why the last try failed, in the update summary's words. */
@Composable
private fun reason(f: ReinstallFailure, release: String): String = when (f.problem) {
    ReinstallProblem.Missing -> stringResource(R.string.workspace_packages_missing_removed, release)
    ReinstallProblem.TimedOut -> stringResource(R.string.workspace_packages_missing_timed_out)
    ReinstallProblem.Locked -> stringResource(R.string.workspace_packages_missing_locked)
    ReinstallProblem.UnknownAgent, ReinstallProblem.Failed -> f.detail.ifEmpty { stringResource(R.string.workspace_packages_missing_failed) }
}

// Room for apk's last line at the largest font size.
private const val MAX_REASON_LINES = 4
