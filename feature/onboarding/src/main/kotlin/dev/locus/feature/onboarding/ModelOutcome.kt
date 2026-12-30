package dev.locus.feature.onboarding

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelNames
import dev.locus.core.model.ProviderConfig
import dev.locus.core.ui.providerName

/** Where the model new chats use stands, as the Check and Ready steps say it. [Connected] is only said after a check that passed. */
internal enum class ModelOutcome(val tone: Tone) {
    Missing(Tone.Caution), Checking(Tone.Neutral), Waiting(Tone.Neutral), Failed(Tone.Critical), Connected(Tone.Live), NotChecked(Tone.Neutral);

    /** Something the person has to do before a chat can answer. */
    val blocks get() = this == Missing || this == Failed
}

internal fun modelOutcome(state: OnboardingUiState, viewModel: OnboardingViewModel): ModelOutcome = when {
    state.defaultProvider == null -> ModelOutcome.Missing
    viewModel.modelTest.running -> ModelOutcome.Checking
    viewModel.modelTest.error == UiText.Res(R.string.onboarding_test_model_downloading) -> ModelOutcome.Waiting
    viewModel.modelTest.error != null || viewModel.modelCheck == ModelCheck.Rejected -> ModelOutcome.Failed
    viewModel.modelCheck == ModelCheck.Connected -> ModelOutcome.Connected
    else -> ModelOutcome.NotChecked
}

/** "Anthropic · Claude Opus 5.5". */
@Composable
internal fun modelLine(provider: ProviderConfig) = stringResource(R.string.onboarding_test_model_value, providerName(provider.name), ModelNames.display(provider.model))

/** The model's state as the step's main thing, with what to do about it. */
@Composable
internal fun ModelSurface(outcome: ModelOutcome, state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val provider = state.defaultProvider
    StateSurface(outcome.tone, quietEnd = outcome == ModelOutcome.Connected) {
        StateHeader(
            title = stringResource(
                when (outcome) {
                    ModelOutcome.Missing -> R.string.onboarding_model_missing
                    ModelOutcome.Checking -> R.string.onboarding_test_model_running
                    ModelOutcome.Waiting -> R.string.onboarding_model_waiting
                    ModelOutcome.Failed -> R.string.onboarding_model_failed
                    ModelOutcome.Connected -> R.string.onboarding_model_connected
                    ModelOutcome.NotChecked -> R.string.onboarding_model_unchecked
                },
            ),
            tone = outcome.tone,
            label = provider?.let { modelLine(it) },
            icon = when (outcome) {
                ModelOutcome.Connected -> LocusIcons.Check
                ModelOutcome.Failed -> LocusIcons.Error
                else -> LocusIcons.Sparkle
            },
            trailing = if (outcome == ModelOutcome.Checking) ({ InlineSpinner() }) else null,
        )
        val said = if (outcome == ModelOutcome.Missing) stringResource(R.string.onboarding_model_missing_body) else (viewModel.modelTest.error ?: viewModel.modelTest.result ?: viewModel.providerSave.error)?.asString()
        if (said != null) Text(said, Modifier.padding(top = Spacing.md), style = LocusType.rowTitle)
        val again = stringResource(R.string.onboarding_test_again)
        when (outcome) {
            ModelOutcome.Missing -> MainButton(stringResource(R.string.onboarding_provider_title), { viewModel.changeKey(null) }, Modifier.padding(top = Spacing.lg).fillMaxWidth())
            ModelOutcome.Failed -> JoinedButtons(
                quiet = ButtonSpec(again, viewModel::testModel),
                main = ButtonSpec(changeLabel(provider), { viewModel.changeKey(provider) }),
                modifier = Modifier.padding(top = Spacing.lg),
            )
            ModelOutcome.Connected -> TextButton(onClick = viewModel::testModel, Modifier.align(Alignment.End)) { Text(again) }
            ModelOutcome.NotChecked -> MainButton(again, viewModel::testModel, Modifier.padding(top = Spacing.lg).fillMaxWidth(), tonal = true)
            ModelOutcome.Checking, ModelOutcome.Waiting -> Unit
        }
    }
}

/** A model with a key gets a new key; the phone's own or a ChatGPT plan's gets another model. */
@Composable
private fun changeLabel(provider: ProviderConfig?) =
    stringResource(if (provider?.requiresKey == true && provider.format != ApiFormat.CHATGPT) R.string.onboarding_model_change_key else R.string.onboarding_model_change)
