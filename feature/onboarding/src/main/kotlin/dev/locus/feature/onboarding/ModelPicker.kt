package dev.locus.feature.onboarding

import dev.locus.core.designsystem.RadioRow
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.asString
import androidx.compose.foundation.selection.selectableGroup
import dev.locus.core.ui.descriptionText
import dev.locus.core.ui.text
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import dev.locus.core.model.ProviderConfig
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.meterFraction
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.ApiFormat
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ui.displayName
import dev.locus.core.ui.noteText
import dev.locus.core.ui.providerName

/** The model new chats use. "Connected" only when its key was checked and accepted; anything else says what is known. */
@Composable
internal fun SavedModel(provider: ProviderConfig, viewModel: OnboardingViewModel) {
    val (tone, title) = when (viewModel.modelCheck) {
        ModelCheck.Connected -> Tone.Live to R.string.onboarding_model_connected
        ModelCheck.NotChecked -> Tone.Caution to R.string.onboarding_model_unchecked
        ModelCheck.Rejected -> Tone.Critical to R.string.onboarding_model_failed
        null -> Tone.Brand to R.string.onboarding_provider_in_use
    }
    StateSurface(tone) {
        StateHeader(stringResource(title), tone, label = modelLine(provider), icon = if (tone == Tone.Live) LocusIcons.Check else LocusIcons.Sparkle)
        val detail = viewModel.providerSave.run { error ?: result }?.takeIf { viewModel.modelCheck != ModelCheck.Connected }
        if (detail != null) Text(detail.asString(), Modifier.padding(top = Spacing.md), style = LocusType.rowTitle)
    }
}

@Composable
internal fun SavedProvider(provider: ProviderConfig, isDefault: Boolean, onUse: () -> Unit) = RadioRow(
    providerName(provider.name),
    selected = isDefault,
    onSelect = onUse,
    subtitle = provider.model.ifBlank { stringResource(R.string.onboarding_provider_no_model) },
    subtitleMaxLines = 2,
    leading = { ProviderBadge(provider.name, provider.baseUrl, provider.format == ApiFormat.ON_DEVICE, size = IconSize.tile, model = provider.model) },
)

@Composable
internal fun PresetList(viewModel: OnboardingViewModel) {
    val res = LocalResources.current
    JoinedList {
        viewModel.presets.forEach { preset ->
            piece {
                ListRow(
                    preset.displayName(res),
                    subtitle = preset.noteText(res),
                    // The note says what to enter; cutting it mid-instruction loses the point.
                    subtitleMaxLines = Int.MAX_VALUE,
                    onClick = { viewModel.pickPreset(preset) },
                    leading = { ProviderBadge(preset.name, preset.baseUrl, preset.format == ApiFormat.ON_DEVICE, size = IconSize.tile) },
                    titleMaxLines = 2,
                    strong = true,
                )
            }
        }
    }
}

@Composable
internal fun ColumnScope.OnDevicePicker(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val draft = viewModel.provider ?: return
    SupportingText(stringResource(R.string.onboarding_provider_device_note), Modifier.padding(horizontal = Spacing.sm))
    JoinedList(Modifier.selectableGroup()) {
        state.onDeviceModels.forEach { (m, modelState) ->
            piece {
                Column(Modifier.padding(bottom = Spacing.sm)) {
                    RadioRow(
                        stringResource(R.string.onboarding_provider_device_model_size, m.name, m.sizeBytes / 1e9), draft.model == m.id, { viewModel.editProvider { it.copy(model = m.id) } },
                        subtitle = m.descriptionText(), subtitleMaxLines = Int.MAX_VALUE, titleMaxLines = 2,
                    )
                    Column(Modifier.padding(horizontal = Spacing.lg)) {
                        remember(m.id) { viewModel.ramWarning(m.id) }?.text(LocalResources.current, m.name)?.let { WrappingStatusLine(it, Tone.Caution, maxLines = Int.MAX_VALUE) }
                        DownloadState(m.id, modelState, viewModel)
                    }
                }
            }
        }
    }
}

/** The model's download, with what can be done about it now. */
@Composable
private fun ColumnScope.DownloadState(id: String, state: ModelState, viewModel: OnboardingViewModel) {
    when (state) {
        ModelState.NotDownloaded -> TextButton(onClick = { viewModel.downloadModel(id) }, Modifier.align(Alignment.End)) { Text(stringResource(R.string.onboarding_provider_device_download)) }
        is ModelState.Downloading -> {
            Meter(meterFraction(state.bytes, state.total), tone = Tone.Live, contentDescription = stringResource(R.string.onboarding_provider_device_download_progress))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.onboarding_provider_device_progress, state.bytes / 1_000_000, state.total / 1_000_000), Modifier.weight(1f), style = LocusType.mono)
                TextButton(onClick = { viewModel.pauseModel(id) }) { Text(stringResource(R.string.onboarding_provider_device_pause)) }
            }
            if (state.wifiOnly) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SupportingText(stringResource(R.string.onboarding_provider_device_wifi_only), Modifier.weight(1f))
                    TextButton(onClick = { viewModel.downloadModelOverAnyNetwork(id) }) { Text(stringResource(R.string.onboarding_provider_device_use_mobile_data)) }
                }
            }
        }
        ModelState.Verifying -> StatusLine(stringResource(R.string.onboarding_provider_device_verifying), Tone.Neutral)
        ModelState.Ready -> StatusLine(stringResource(R.string.onboarding_provider_device_downloaded), Tone.Live)
        is ModelState.Failed -> {
            WrappingStatusLine(state.message, Tone.Critical, maxLines = Int.MAX_VALUE)
            TextButton(onClick = { viewModel.downloadModel(id) }, Modifier.align(Alignment.End)) { Text(stringResource(R.string.onboarding_provider_device_retry)) }
        }
    }
}
