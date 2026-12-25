package dev.locus.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.RadioRow
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.joinSentences
import dev.locus.core.designsystem.rememberLocalNetworkGate
import dev.locus.core.designsystem.retirementFactText
import dev.locus.core.llm.SpeechProblem
import dev.locus.core.model.ModelRetirements
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RetirementStatus
import dev.locus.core.ui.text
import java.time.Instant

/** How "Play a sample" is going. */
internal sealed interface VoiceSample {
    data object Idle : VoiceSample
    data object Playing : VoiceSample
    data object Played : VoiceSample

    /** [detail]: the provider's own words, when it refused the request. */
    data class Failed(val problem: SpeechProblem, val detail: String?) : VoiceSample
}

/** What the voice choice shows besides the setting itself, and what it can do. */
internal class OwnVoiceUi(
    /** The user's providers that can be asked for speech ([OwnVoice.canSpeak]). */
    val providers: List<ProviderConfig> = emptyList(),
    val sample: VoiceSample = VoiceSample.Idle,
    val onSample: (String) -> Unit = {},
    val onStopSample: () -> Unit = {},
    val onOpenModels: () -> Unit = {},
    /** The speech model's retirement ([ownVoiceRetirement]), or null. */
    val retirement: RetirementStatus? = null,
)

/**
 * [own]'s speech model's retirement at [now], where its provider among [providers] is the maker's own API: a server of
 * the user's own that serves the same name has none.
 */
internal fun ownVoiceRetirement(own: OwnVoice, providers: List<ProviderConfig>, now: Instant): RetirementStatus? =
    own.providerIn(providers)?.takeIf { own.on }?.let { ModelRetirements.status(it, now, own.model) }

/** The phone's voice or the user's own (docs/design/voice-mode.md, "Your own voice"), and the own one's provider, model and name. */
internal fun LazyListScope.ownVoiceSection(own: OwnVoice, ui: OwnVoiceUi, onChange: ((OwnVoice) -> OwnVoice) -> Unit) {
    item { SectionLabel(stringResource(R.string.settings_voice_own_section), SectionPadding) }
    item {
        CardGroup {
            RadioRow(
                stringResource(R.string.settings_voice_phone_title), selected = !own.on, onSelect = { onChange { it.copy(on = false) } },
                subtitle = stringResource(R.string.settings_voice_phone_subtitle), subtitleMaxLines = Int.MAX_VALUE,
            )
            GroupDivider()
            RadioRow(
                stringResource(R.string.settings_voice_own_title), selected = own.on, onSelect = { onChange { it.copy(on = true) } },
                subtitle = stringResource(R.string.settings_voice_own_subtitle), subtitleMaxLines = Int.MAX_VALUE,
            )
        }
    }
    if (!own.on) return
    ui.retirement?.let { status -> item { OwnVoiceRetirement(status, own.model, onUsePhone = { onChange { it.copy(on = false) } }) } }
    item { SectionLabel(stringResource(R.string.settings_voice_own_provider), SectionPadding) }
    item {
        CardGroup {
            ui.providers.forEach { p ->
                RadioRow(
                    p.name, selected = p.id == own.providerId, onSelect = { onChange { it.copy(providerId = p.id) } },
                    subtitle = providerHost(p), titleMaxLines = 2,
                )
                GroupDivider()
            }
            AddRow(stringResource(R.string.settings_voice_own_add), onClick = ui.onOpenModels)
        }
    }
    item { SectionNote(stringResource(R.string.settings_voice_own_provider_note), NotePadding) }
    item { VoiceDetails(own, ui, onChange) }
    item { SectionNote(stringResource(R.string.settings_voice_own_note), NotePadding) }
}

/** The speech model is being retired or was switched off, and what to use instead: the phone's voice with a tap, or another provider below. */
@Composable
private fun OwnVoiceRetirement(status: RetirementStatus, model: String, onUsePhone: () -> Unit) {
    // The ID as typed below, so it's plain which field it is about.
    val fact = retirementFactText(LocalResources.current, status, model.trim())
    Banner(
        joinSentences(listOf(fact, stringResource(R.string.settings_voice_own_retirement_instead))),
        Tone.Caution,
        // It can appear while the model's name is typed further down.
        Modifier.fillMaxWidth().padding(top = Spacing.sm).semantics { liveRegion = LiveRegionMode.Polite },
        actionsBelow = true,
    ) { TextButton(onClick = onUsePhone) { Text(stringResource(R.string.settings_voice_own_use_phone)) } }
}

@Composable
private fun VoiceDetails(own: OwnVoice, ui: OwnVoiceUi, onChange: ((OwnVoice) -> OwnVoice) -> Unit) {
    // Typed here first: the store answers a moment later, and the cursor would jump.
    var model by remember { mutableStateOf(own.model) }
    var voice by remember { mutableStateOf(own.voice) }
    Column(Modifier.padding(top = Spacing.md, bottom = Spacing.xs), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        NameField(model, R.string.settings_voice_own_model, R.string.settings_voice_own_model_note) { text ->
            model = text
            onChange { it.copy(model = text.trim()) }
        }
        NameField(voice, R.string.settings_voice_own_name, R.string.settings_voice_own_name_note) { text ->
            voice = text
            onChange { it.copy(voice = text.trim()) }
        }
        SampleButton(own, ui)
    }
}

@Composable
private fun NameField(value: String, label: Int, note: Int, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange,
        label = { Text(stringResource(label)) },
        supportingText = { Text(stringResource(note)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SampleButton(own: OwnVoice, ui: OwnVoiceUi) {
    val provider = own.providerIn(ui.providers)
    val playing = ui.sample == VoiceSample.Playing
    val gate = rememberLocalNetworkGate()
    val line = stringResource(R.string.settings_voice_sample_text)
    OutlinedButton(
        onClick = { if (playing) ui.onStopSample() else gate.run(provider?.baseUrl.orEmpty()) { ui.onSample(line) } },
        enabled = playing || (provider != null && own.complete),
    ) {
        if (playing) {
            InlineSpinner(size = IconSize.small)
            Spacer(Modifier.size(Spacing.sm))
        }
        Text(stringResource(if (playing) R.string.settings_voice_sample_stop else R.string.settings_voice_sample))
    }
    val live = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    val inset = Modifier.padding(horizontal = Spacing.lg)
    when (val sample = ui.sample) {
        VoiceSample.Idle -> if (provider == null || !own.complete) SupportingText(stringResource(R.string.settings_voice_sample_incomplete), inset)
        VoiceSample.Playing -> Unit
        VoiceSample.Played -> SupportingText(stringResource(R.string.settings_voice_sample_played), inset.then(live))
        is VoiceSample.Failed -> Banner(
            listOfNotNull(sample.problem.text(LocalResources.current), sample.detail).joinToString("\n"), Tone.Critical, live,
        )
    }
}
