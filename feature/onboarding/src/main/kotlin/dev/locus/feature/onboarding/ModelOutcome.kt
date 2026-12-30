package dev.locus.feature.onboarding

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.annotation.StringRes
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
internal enum class ModelOutcome(val tone: Tone, @StringRes val title: Int, val icon: ImageVector = LocusIcons.Sparkle) {
    Missing(Tone.Caution, R.string.onboarding_model_missing),
    Checking(Tone.Neutral, R.string.onboarding_test_model_running),
    Waiting(Tone.Neutral, R.string.onboarding_model_waiting),
    Failed(Tone.Critical, R.string.onboarding_model_failed, LocusIcons.Error),
    Connected(Tone.Live, R.string.onboarding_model_connected, LocusIcons.Check),
    NotChecked(Tone.Neutral, R.string.onboarding_model_unchecked);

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

/** What the last check or save said about the model, or what's missing. */
internal fun modelNote(outcome: ModelOutcome, viewModel: OnboardingViewModel): UiText? =
    if (outcome == ModelOutcome.Missing) UiText.Res(R.string.onboarding_model_missing_body)
    else viewModel.modelTest.run { error ?: result } ?: viewModel.providerSave.run { error ?: result.takeIf { outcome == ModelOutcome.NotChecked } }

/** The model's state as the step's main thing: [said] about it, and what to do. */
@Composable
internal fun ModelSurface(outcome: ModelOutcome, provider: ProviderConfig?, said: UiText?, onTest: () -> Unit, onChange: () -> Unit) {
    StateSurface(outcome.tone, quietEnd = outcome == ModelOutcome.Connected) {
        StateHeader(
            stringResource(outcome.title), outcome.tone, label = provider?.let { modelLine(it) }, icon = outcome.icon,
            trailing = if (outcome == ModelOutcome.Checking) ({ InlineSpinner() }) else null,
        )
        if (said != null) Text(said.asString(), Modifier.padding(top = Spacing.md), style = LocusType.rowTitle)
        ModelAction(outcome, provider, onTest, onChange)
    }
}

/** What to do next about the model: choose one, change it, or check it (again). */
@Composable
private fun ColumnScope.ModelAction(outcome: ModelOutcome, provider: ProviderConfig?, onTest: () -> Unit, onChange: () -> Unit) {
    val again = stringResource(R.string.onboarding_test_again)
    val main = Modifier.padding(top = Spacing.lg).fillMaxWidth()
    when (outcome) {
        ModelOutcome.Missing -> MainButton(stringResource(R.string.onboarding_provider_title), onChange, main)
        ModelOutcome.Failed -> JoinedButtons(quiet = ButtonSpec(again, onTest), main = ButtonSpec(changeLabel(provider), onChange), main)
        ModelOutcome.Connected -> TextButton(onClick = onTest, Modifier.align(Alignment.End)) { Text(again) }
        ModelOutcome.NotChecked -> MainButton(stringResource(R.string.onboarding_test_now), onTest, main, tonal = true)
        ModelOutcome.Waiting -> MainButton(again, onTest, main, tonal = true)
        ModelOutcome.Checking -> Unit
    }
}

/** A model with a key gets a new key; the phone's own or a ChatGPT plan's gets another model. */
@Composable
private fun changeLabel(provider: ProviderConfig?) =
    stringResource(if (provider?.requiresKey == true && provider.format != ApiFormat.CHATGPT) R.string.onboarding_model_change_key else R.string.onboarding_model_change)
