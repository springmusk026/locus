package dev.locus.feature.onboarding

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.LinuxSetupState
import dev.locus.core.data.linux.PackageState
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.DestinationLink
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LinuxConsentSheet
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.RowCheckbox
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.StatusPill
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.checkChoice
import dev.locus.core.designsystem.destinationPath
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.ui.asString
import dev.locus.core.ui.toUiText

@Composable
internal fun LinuxStep(state: OnboardingUiState, viewModel: OnboardingViewModel, onOpenWorkspace: () -> Unit) {
    val setup by viewModel.linuxSetup.collectAsStateWithLifecycle()
    val linux = state.linux
    LaunchedEffect(linux) { if (linux == LinuxStatus.Ready) viewModel.refreshPackages() }
    StepHeading(stringResource(R.string.onboarding_linux_title), stringResource(R.string.onboarding_linux_body))
    LinuxSurface(linux, setup, viewModel)
    if (linux is LinuxStatus.Unavailable) return
    if (linux != LinuxStatus.Ready) Downloads(onOpenWorkspace)
    StepGroup(stringResource(R.string.onboarding_linux_tools_label)) {
        JoinedList {
            LinuxPackage.entries.forEach { p ->
                piece { Package(p, setup.packages[p] ?: PackageState.Unknown, ticked = p in viewModel.packages, busy = setup.running) { viewModel.togglePackage(p) } }
            }
        }
    }
    SupportingText(stringResource(R.string.onboarding_linux_packages_note), Modifier.padding(horizontal = Spacing.sm))
    // The install notice before anything is downloaded (docs/design/linux-setup.md, "Consent").
    val consent by viewModel.linuxConsent.asking.collectAsStateWithLifecycle()
    SheetFor(consent) { LinuxConsentSheet(it.summary.asString(), onAccept = viewModel.linuxConsent::accept, onDismiss = viewModel.linuxConsent::dismiss) }
}

/** Linux's state, once there is one to tell: installing, installed, failed or not possible on this phone. */
@Composable
private fun LinuxSurface(linux: LinuxStatus, setup: LinuxSetupState, viewModel: OnboardingViewModel) {
    val installing = linux as? LinuxStatus.Installing
    val error = (linux as? LinuxStatus.Failed)?.text?.asString() ?: setup.error?.toUiText()?.asString()
    when {
        setup.running || installing != null -> StateSurface(Tone.Neutral, quietEnd = setup.cancellable) {
            val phase = installing?.stepText?.asString() ?: setup.phase?.asString() ?: stringResource(R.string.onboarding_linux_working)
            StateHeader(phase, Tone.Neutral, label = stringResource(R.string.onboarding_linux_alpine), icon = LocusIcons.Terminal)
            Meter(installing?.fraction ?: setup.progress, Modifier.padding(vertical = Spacing.md), tone = Tone.Live, contentDescription = stringResource(R.string.onboarding_linux_progress))
            SupportingText(stringResource(R.string.onboarding_linux_background_note), style = LocusType.rowSupporting)
            if (setup.cancellable) TextButton(onClick = viewModel::cancelLinux, Modifier.align(Alignment.End)) { Text(stringResource(R.string.onboarding_linux_cancel_install)) }
        }
        error != null -> StateSurface(Tone.Critical) {
            StateHeader(stringResource(R.string.onboarding_linux_failed), Tone.Critical, label = stringResource(R.string.onboarding_linux_alpine), icon = LocusIcons.Terminal)
            Text(error, Modifier.padding(top = Spacing.md), style = LocusType.rowTitle)
        }
        linux is LinuxStatus.Unavailable -> StateSurface(Tone.Neutral) {
            Text(linux.reasonText.asString(), style = LocusType.rowTitle)
        }
        linux == LinuxStatus.Ready -> StateSurface(Tone.Live) {
            StateHeader(
                stringResource(R.string.onboarding_linux_ready), Tone.Live, label = stringResource(R.string.onboarding_linux_alpine), icon = LocusIcons.Check,
                below = setup.message?.toUiText()?.asString() ?: stringResource(R.string.onboarding_linux_installed_note),
            )
        }
    }
}

/**
 * F-Droid's inclusion policy: downloading programs must be an explicit opt-in that says it bypasses F-Droid's checks, and
 * declining must be as easy as accepting ("Continue without Linux").
 */
@Composable
private fun Downloads(onOpenWorkspace: () -> Unit) {
    JoinedList {
        piece { Fact(LocusIcons.Import, stringResource(R.string.onboarding_linux_downloads_title), stringResource(R.string.onboarding_linux_downloads_body)) }
    }
    // Where to do it later, as a link (Home → Workspace opens the same screen).
    DestinationLink(
        destinationPath(stringResource(R.string.onboarding_linux_workspace_link)),
        onNavigate = onOpenWorkspace,
        modifier = Modifier.padding(horizontal = Spacing.sm),
        hint = stringResource(R.string.onboarding_linux_later_hint, stringResource(DesignR.string.common_install_linux)),
    )
}

/** One tool to add, with its checkbox while it can be chosen and its state in words otherwise. */
@Composable
private fun Package(pkg: LinuxPackage, state: PackageState, ticked: Boolean, busy: Boolean, onToggle: () -> Unit) {
    val installed = state == PackageState.Installed
    val on = installed || ticked
    ListRow(
        pkg.label,
        Modifier.checkChoice(on, enabled = !installed && !busy) { onToggle() },
        subtitle = stringResource(pkg.noteRes),
        subtitleMaxLines = Int.MAX_VALUE,
        meta = (state as? PackageState.Failed)?.let { failed -> { OutputBlock(failed.detail.asString()) } },
        trailing = {
            when (state) {
                PackageState.Installed -> StatusPill(stringResource(R.string.onboarding_linux_package_installed), Tone.Live)
                PackageState.Queued -> StatusPill(stringResource(R.string.onboarding_linux_package_waiting), Tone.Neutral)
                PackageState.Installing -> InlineSpinner(contentDescription = stringResource(R.string.onboarding_linux_installing))
                is PackageState.Failed -> StatusPill(stringResource(R.string.onboarding_linux_failed), Tone.Critical)
                PackageState.Unknown -> Unit
            }
            if (!installed) RowCheckbox(on, enabled = !busy)
        },
    )
}

/** Install what's ticked, or go on without: both as large, so declining is as easy as accepting. */
@Composable
internal fun LinuxBottom(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val setup by viewModel.linuxSetup.collectAsStateWithLifecycle()
    val linux = state.linux
    val toInstall = LinuxPackage.entries.count { it in viewModel.packages && setup.packages[it] != PackageState.Installed }
    val ready = linux == LinuxStatus.Ready
    val busy = setup.running || linux is LinuxStatus.Installing
    val goOn = stringResource(if (ready || busy) R.string.onboarding_action_continue else R.string.onboarding_action_continue_without_linux)
    val nothingToInstall = linux is LinuxStatus.Unavailable || (ready && toInstall == 0)
    if (busy || nothingToInstall) {
        MainButton(goOn, { viewModel.next() }, Modifier.fillMaxWidth())
        return
    }
    val linuxLabel = stringResource(DesignR.string.common_install_linux)
    val install = when {
        ready -> stringResource(R.string.onboarding_linux_install_selected, toInstall)
        linux is LinuxStatus.Failed -> stringResource(R.string.onboarding_linux_retry_download)
        toInstall > 0 -> pluralStringResource(R.plurals.onboarding_linux_install_with_tools, toInstall, linuxLabel, toInstall)
        else -> linuxLabel
    }
    JoinedButtons(quiet = ButtonSpec(goOn, { viewModel.next() }), main = ButtonSpec(install, { viewModel.setUpLinux() }), stack = true)
}
