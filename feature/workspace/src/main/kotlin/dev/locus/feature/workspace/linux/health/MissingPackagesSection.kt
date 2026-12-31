package dev.locus.feature.workspace.linux.health

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.isLargeFont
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
    val offline = missing.run?.error?.takeIf { !missing.running }
    Column(modifier.padding(horizontal = Spacing.lg)) {
        SectionLabel(
            pluralStringResource(R.plurals.workspace_packages_missing_title, missing.packages.size, missing.packages.size),
            large = true,
            // Not beside the offline notice, whose Try again is the same.
            action = stringResource(R.string.workspace_packages_reinstall_all).takeIf { idle && offline == null && missing.packages.any(::canReinstall) && missing.packages.size > 1 },
            onAction = onReinstallAll,
        )
        SectionNote(stringResource(if (missing.blocked) R.string.workspace_packages_busy_note else R.string.workspace_packages_missing_note), Modifier.padding(bottom = Spacing.md))
        missing.phase?.takeIf { missing.running }?.let { phase ->
            val text = phase.asString()
            SupportingText(text, style = LocusType.rowSupporting)
            Meter(missing.progress, Modifier.padding(top = Spacing.xs, bottom = Spacing.md), size = MeterSize.Medium, contentDescription = text)
        }
        offline?.let { error ->
            StateSurface(Tone.Caution, Modifier.padding(bottom = Spacing.md)) {
                StateHeader(stringResource(R.string.workspace_packages_missing_offline_title), Tone.Caution, icon = LocusIcons.Alert)
                Text(stringResource(R.string.workspace_packages_missing_offline, error.asString()), Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
                MainButton(stringResource(R.string.workspace_packages_try_again), onReinstallAll, Modifier.fillMaxWidth().padding(top = Spacing.lg), enabled = idle)
            }
        }
        JoinedList { missing.packages.forEach { p -> piece { MissingRow(p, missing, idle, onReinstall) } } }
    }
}

/** False for a package this release of Alpine doesn't have: asking for it again fails the same way. */
internal fun canReinstall(p: MissingPackage): Boolean = p.failure?.problem != ReinstallProblem.Missing

@Composable
private fun MissingRow(p: MissingPackage, missing: MissingState, idle: Boolean, onReinstall: (String) -> Unit) {
    val busy = missing.run?.busy(p.name) == true
    val failure = p.failure
    val large = isLargeFont()
    val button: @Composable () -> Unit = {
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
    }
    val offered = busy || canReinstall(p)
    ListRow(
        title = p.name,
        subtitle = when {
            busy -> stringResource(R.string.workspace_packages_missing_installing)
            failure != null -> reason(failure, missing.release)
            else -> stringResource(R.string.workspace_packages_missing_not_installed)
        },
        subtitleMaxLines = MAX_REASON_LINES,
        strong = true,
        // Beside large text the word broke ("Reinstal / l"): under it there.
        meta = button.takeIf { offered && large },
        trailing = if (offered && !large) ({ button() }) else null,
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
