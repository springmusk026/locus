package dev.locus.feature.workspace.linux

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.device.LinuxHeatAdvice
import dev.locus.core.designsystem.LinuxConsentSheet
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.screenContentPadding
import dev.locus.feature.workspace.HeatNotice
import dev.locus.feature.workspace.R

/**
 * [LinuxPage] as a screen of its own, opened from Workspace's Linux row and from wherever Linux is needed; with what it
 * asks: the install notice before anything is downloaded (docs/design/linux-setup.md, "Consent") and the question on a
 * metered connection.
 */
@Composable
fun LinuxRoute(onBack: () -> Unit, onOpenTerminal: () -> Unit, onOpenHealth: () -> Unit) {
    val viewModel: LinuxViewModel = hiltViewModel()
    val consent by viewModel.consent.asking.collectAsStateWithLifecycle()
    SheetFor(consent) { LinuxConsentSheet(it.summary.asString(), onAccept = viewModel.consent::accept, onDismiss = viewModel.consent::dismiss) }
    MeteredQuestion(viewModel.metered)
    LinuxOutcome()
    LocusScreen(
        stringResource(R.string.workspace_linux_title),
        onBack = onBack,
        largeTitle = true,
        bottomBar = { viewModel.heat?.let { HeatAdvice(it) } },
    ) { padding -> LinuxPage(screenContentPadding(padding), onOpenTerminal, onOpenHealth) }
}

@Composable
private fun HeatAdvice(advice: LinuxHeatAdvice) {
    val hot by advice.suggestion.collectAsStateWithLifecycle()
    if (hot.isNotEmpty()) HeatNotice(hot, onDismiss = advice::dismiss, onStop = advice::stopAll)
}
