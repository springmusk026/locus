package dev.locus.feature.onboarding

import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.background
import androidx.compose.ui.platform.LocalLayoutDirection
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.SupportingText
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.rememberTransition
import dev.locus.core.designsystem.PageMotion
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import dev.locus.core.designsystem.LocalNetworkGate
import dev.locus.core.designsystem.rememberLocalNetworkGate
import dev.locus.core.designsystem.MainButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.LocusTopBar
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone

/**
 * First-run setup, also re-runnable from Settings. [onFinish] gets the id of a first chat when one
 * was started; [onExit] leaves from the first step (closing the app on a first run).
 */
@Composable
fun OnboardingRoute(
    onFinish: (chatId: String?) -> Unit,
    onExit: () -> Unit,
    /** Opens the Workspace, where Linux can be installed later; back returns to this step. */
    onOpenWorkspace: () -> Unit = {},
    viewModel: OnboardingViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val step = viewModel.step
    val transition = rememberStepTransition(step) { viewModel.back() }
    val localNetwork = rememberLocalNetworkGate()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.returned() }

    LocusScreen(
        title = stringResource(step.titleRes),
        bottomBar = { BottomAction(step, state, viewModel, localNetwork, onFinish) },
        topBar = { StepBar(step, onBack = { if (!viewModel.back()) onExit() }, onSkip = { viewModel.next() }) },
    ) { padding ->
        val layout = LocalLayoutDirection.current
        rememberTransition(transition, label = "step").AnimatedContent(
            Modifier.padding(padding),
            transitionSpec = { PageMotion.byDepth(initialState.ordinal, targetState.ordinal, layout) },
        ) { current ->
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.lg),
            ) {
                when (current) {
                    Step.Intro -> IntroStep()
                    Step.Privacy -> PrivacyStep(viewModel)
                    Step.Provider -> ProviderStep(state, viewModel, localNetwork)
                    Step.Identity -> IdentityFields(state, viewModel)
                    Step.Linux -> LinuxStep(state, viewModel, onOpenWorkspace)
                    Step.Ssh -> SshStep(state, viewModel, localNetwork)
                    Step.Connectors -> ConnectorsStep(state, viewModel, localNetwork)
                    Step.Test -> TestStep(state, viewModel)
                    Step.Done -> DoneStep(state, viewModel, onOpenWorkspace)
                }
            }
        }
    }
}

/** How far along setup is, back and Skip. The step's own name is the large title below. */
@Composable
private fun StepBar(step: Step, onBack: () -> Unit, onSkip: () -> Unit) {
    Column {
        LocusTopBar(
            "",
            onBack = onBack,
            // The model step can be left and a model added later (Done and Home say where): "Skip for now".
            actions = {
                val skip = if (step == Step.Provider) R.string.onboarding_screen_skip_for_now else R.string.onboarding_screen_skip
                if (step.skippable) TextButton(onClick = onSkip) { Text(stringResource(skip)) }
            },
        )
        Row(Modifier.padding(horizontal = Spacing.lg), Arrangement.spacedBy(Spacing.md), Alignment.CenterVertically) {
            Meter((step.ordinal + 1f) / Step.entries.size, Modifier.weight(1f), tone = Tone.Brand, contentDescription = stringResource(R.string.onboarding_screen_progress))
            SupportingText(stringResource(R.string.onboarding_screen_step_counter, step.ordinal + 1, Step.entries.size), style = LocusType.label)
        }
    }
}

/** The step's one main button. */
@Composable
private fun BottomAction(step: Step, state: OnboardingUiState, viewModel: OnboardingViewModel, localNetwork: LocalNetworkGate, onFinish: (String?) -> Unit) {
    val wide = Modifier.fillMaxWidth()
    when (step) {
        Step.Provider -> ProviderBottom(
            viewModel.provider, hasModel = state.providers.isNotEmpty(), saving = viewModel.providerSave.running, finishing = viewModel.finishing,
            onSave = { draft -> if (draft.onDevice) viewModel.saveProvider() else localNetwork.run(draft.baseUrl, viewModel::saveProvider) },
            onNext = { viewModel.next() }, onQuickStart = { viewModel.quickStart(state, onFinish) },
        )
        Step.Intro -> StepBottom { MainButton(stringResource(R.string.onboarding_action_get_started), { viewModel.next() }, wide) }
        Step.Privacy -> StepBottom {
            // A deliberate tick, in view beside the button it opens.
            if (consentIsPinned()) Agreement(viewModel)
            MainButton(stringResource(R.string.onboarding_action_continue), { viewModel.applyProfile(); viewModel.next() }, wide, enabled = viewModel.consent)
        }
        Step.Identity -> StepBottom {
            MainButton(
                stringResource(if (viewModel.identitySave.running) R.string.onboarding_shared_saving else R.string.onboarding_action_save_continue),
                { viewModel.saveIdentity { viewModel.next() } }, wide, enabled = viewModel.personaLoaded, busy = viewModel.identitySave.running,
            )
        }
        Step.Linux -> StepBottom {
            val setup by viewModel.linuxSetup.collectAsStateWithLifecycle()
            LinuxBottom(state.linux, setup, viewModel.packages, onNext = { viewModel.next() }, onInstall = { viewModel.setUpLinux() })
        }
        Step.Ssh, Step.Connectors, Step.Test -> StepBottom { MainButton(stringResource(R.string.onboarding_action_continue), { viewModel.next() }, wide) }
        Step.Done -> StepBottom {
            MainButton(
                stringResource(if (state.providers.isEmpty()) R.string.onboarding_action_finish else R.string.onboarding_action_start_chatting),
                { viewModel.finish(startChat = true, onDone = onFinish) }, wide, busy = viewModel.finishing,
                // With something left to do, that is the main button.
                tonal = modelOutcome(state, viewModel).blocks,
            )
        }
    }
}

/** Where a step's button stands, clear of the navigation bar and the keyboard. */
@Composable
internal fun StepBottom(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).navigationBarsPadding().imePadding().padding(Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md),
        content = content,
    )
}
