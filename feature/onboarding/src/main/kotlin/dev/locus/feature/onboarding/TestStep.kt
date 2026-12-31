package dev.locus.feature.onboarding

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.asString
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.ondevice.ModelState

@Composable
internal fun TestStep(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    StepHeading(stringResource(R.string.onboarding_test_title), stringResource(R.string.onboarding_test_body))
    val provider = state.defaultProvider
    LaunchedEffect(provider?.id) {
        if (provider != null && viewModel.modelTest == Job()) viewModel.testModel()
    }
    // The phone's own model, still downloading when it was tested, is tested again once it's there.
    val downloaded = state.onDeviceModels.any { (model, download) -> model.id == provider?.model && download == ModelState.Ready }
    LaunchedEffect(downloaded) {
        if (downloaded && modelOutcome(state, viewModel) == ModelOutcome.Waiting) viewModel.testModel()
    }
    LaunchedEffect(state.linux) {
        if (state.linux == LinuxStatus.Ready && viewModel.linuxTest == Job()) viewModel.testLinux()
    }
    val outcome = modelOutcome(state, viewModel)
    ModelSurface(outcome, provider, modelNote(outcome, viewModel), viewModel::testModel, onChange = { viewModel.changeKey(provider) })
    JoinedList { piece { LinuxRow(state.linux == LinuxStatus.Ready, viewModel.linuxTest, viewModel::testLinux) } }
}

@Composable
private fun LinuxRow(ready: Boolean, job: Job, onTest: () -> Unit) {
    ListRow(
        stringResource(R.string.onboarding_test_linux),
        subtitle = stringResource(if (ready) R.string.onboarding_test_linux_command else R.string.onboarding_test_linux_skipped),
        leading = { ShapedIcon(LocusIcons.Terminal) },
        meta = when {
            !ready -> null
            job.result != null -> ({ OutputBlock(job.result.asString()) })
            else -> ({ JobStatus(job, stringResource(R.string.onboarding_test_linux_running)) })
        },
        trailing = if (ready) ({ TextButton(onClick = onTest, enabled = !job.running) { Text(stringResource(R.string.onboarding_test_run_again)) } }) else null,
        strong = true,
    )
}
