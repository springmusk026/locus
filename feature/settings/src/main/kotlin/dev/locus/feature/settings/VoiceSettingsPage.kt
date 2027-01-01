package dev.locus.feature.settings

import android.provider.Settings
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.Banner
import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.SpeechRecognizer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.speech.OwnVoiceSpeech
import dev.locus.core.data.speech.RecognizerApp
import dev.locus.core.data.speech.RecognizerApps
import dev.locus.core.data.speech.SpeechPlayer
import dev.locus.core.data.speech.VoiceFocus
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RadioRow
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.llm.SpeechException
import dev.locus.core.llm.SpeechProblem
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RetirementStatus
import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Settings → Voice: read-aloud speed and voice mode (docs/design/voice-mode.md). */
@HiltViewModel
class VoiceSettingsViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val settings: SettingsRepository,
    private val speech: OwnVoiceSpeech,
    private val player: SpeechPlayer,
    private val retirements: RetirementNotices = RetirementNotices(null),
) : ViewModel() {
    /** Null until read: the name fields start from what is saved. */
    val voice: StateFlow<VoiceSettings?> = settings.settings.map<_, VoiceSettings?> { it.voice }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The providers the user's own voice can speak through. */
    val providers: StateFlow<List<ProviderConfig>> = settings.settings.map { s -> s.providers.filter(OwnVoice::canSpeak) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The own voice's speech model being retired or switched off by its maker (docs/design/model-retirements.md); null for neither. */
    val retirement: StateFlow<RetirementStatus?> = settings.settings.map { s -> ownVoiceRetirement(s.voice.own, s.providers, retirements.now()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val sampleState = MutableStateFlow<VoiceSample>(VoiceSample.Idle)
    internal val sample: StateFlow<VoiceSample> = sampleState
    private var playing: Job? = null

    /** A reply being read aloud pauses for the sample; a call, or the reply going on, ends it. */
    private val focus by lazy { VoiceFocus(context, quietWhenUnplugged = true) { stopSample() } }

    /** A change ends the sample and its result: they were about the voice before it. */
    fun update(transform: (VoiceSettings) -> VoiceSettings) {
        stopSample()
        viewModelScope.launch { settings.setVoice(transform) }
    }

    /** Says [text] with the own voice as saved, once, never with the phone's: a failure is the answer. */
    fun playSample(text: String) {
        stopSample()
        sampleState.value = VoiceSample.Playing
        playing = viewModelScope.launch {
            val voice = settings.current().voice
            val result = try {
                val audio = speech.audio(voice.own, text)
                focus.request()
                // Not during a call.
                ensureActive()
                player.play(audio, voice.rate)
                VoiceSample.Played
            } catch (e: SpeechException) {
                // Only a refusal's own words add something: the rest say it all in the app's language.
                VoiceSample.Failed(e.problem, e.detail.takeIf { e.problem == SpeechProblem.REFUSED })
            }
            // First, so whoever sees the result finds the sound free.
            focus.abandon()
            sampleState.value = result
        }
    }

    fun stopSample() {
        playing?.cancel()
        playing = null
        focus.abandon()
        sampleState.value = VoiceSample.Idle
    }

    override fun onCleared() = focus.abandon()
}

@Composable
internal fun VoiceRoute(onBack: () -> Unit, onOpenModels: () -> Unit = {}, viewModel: VoiceSettingsViewModel = hiltViewModel()) {
    val voice by viewModel.voice.collectAsStateWithLifecycle()
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val sample by viewModel.sample.collectAsStateWithLifecycle()
    val retirement by viewModel.retirement.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) { onDispose { viewModel.stopSample() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.stopSample() }
    VoiceSettingsPage(voice ?: return, onBack, viewModel::update, OwnVoiceUi(providers, sample, viewModel::playSample, viewModel::stopSample, onOpenModels, retirement))
}

@Composable
internal fun VoiceSettingsPage(voice: VoiceSettings, onBack: () -> Unit, onChange: (transform: (VoiceSettings) -> VoiceSettings) -> Unit, own: OwnVoiceUi = OwnVoiceUi()) {
    val context = LocalContext.current
    val onDevice = remember { Build.VERSION.SDK_INT >= 31 && runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false) }
    val anyRecognizer = remember { SpeechRecognizer.isRecognitionAvailable(context) }
    var apps by remember { mutableStateOf(RecognizerApps.installed(context)) }
    // One may have been installed or removed meanwhile.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { apps = RecognizerApps.installed(context) }
    SettingsPageScaffold(stringResource(R.string.settings_voice_title), onBack) {
        item { SectionLabel(stringResource(R.string.settings_voice_speaking_section), Modifier.setting(Setting.SpeechSpeed), large = true) }
        item {
            JoinedList {
                // Drag freely; saved when let go, so the store isn't written on every frame.
                piece {
                    var speed by remember(voice.rate) { mutableFloatStateOf(voice.rate) }
                    Column(Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)) {
                        Text(stringResource(R.string.settings_voice_speed, VoiceSettings.rateLabel(speed)), style = LocusType.cardTitle)
                        SupportingText(
                            stringResource(R.string.settings_voice_speed_note),
                        )
                        Slider(
                            value = speed,
                            onValueChange = { speed = it },
                            onValueChangeFinished = { onChange { v -> v.copy(speechRate = speed) } },
                            valueRange = VoiceSettings.MIN_RATE..VoiceSettings.MAX_RATE,
                            // The stops between the two ends.
                            steps = VoiceSettings.RATES.size - 2,
                            modifier = Modifier.semantics { stateDescription = VoiceSettings.rateLabel(speed) },
                        )
                    }
                }
                piece {
                    ListRow(
                        title = stringResource(R.string.settings_voice_engine_title),
                        modifier = Modifier.setting(Setting.SpeechEngine),
                        subtitle = stringResource(R.string.settings_voice_engine_subtitle),
                        // Read whole: the last words say what's there.
                        subtitleMaxLines = 3,
                        onClick = {
                            runCatching { context.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        },
                        leading = { IconTile(LocusIcons.Speaker) },
                        trailing = { RowChevron() },
                    )
                }
            }
        }
        ownVoiceSection(voice.own, own) { change -> onChange { it.copy(own = change(it.own)) } }
        item { SectionLabel(stringResource(R.string.settings_voice_mode_section), large = true) }
        // No recognizer: voice mode can't listen, so its switches are off limits and one line says why.
        if (!anyRecognizer) {
            item {
                Banner(stringResource(R.string.settings_voice_no_recognizer), Tone.Caution, Modifier.padding(bottom = Spacing.sm)) {
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
                    }) { Text(stringResource(R.string.settings_voice_speech_settings)) }
                }
            }
        }
        item {
            JoinedList {
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_voice_listen_title),
                        modifier = Modifier.setting(Setting.ListenAfterReply),
                        checked = voice.autoListen,
                        onCheckedChange = { on -> onChange { it.copy(autoListen = on) } },
                        subtitle = stringResource(R.string.settings_voice_listen_subtitle),
                        icon = LocusIcons.Mic,
                        enabled = anyRecognizer,
                    )
                }
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_voice_status_title),
                        modifier = Modifier.setting(Setting.SayStatus),
                        checked = voice.spokenStatus,
                        onCheckedChange = { on -> onChange { it.copy(spokenStatus = on) } },
                        subtitle = stringResource(R.string.settings_voice_status_subtitle),
                        icon = LocusIcons.Activity,
                        enabled = anyRecognizer,
                    )
                }
                piece {
                    SwitchRow(
                        title = stringResource(R.string.settings_voice_interrupt_title),
                        modifier = Modifier.setting(Setting.Interrupt),
                        checked = voice.interruptByVoice,
                        onCheckedChange = { on -> onChange { it.copy(interruptByVoice = on) } },
                        subtitle = stringResource(R.string.settings_voice_interrupt_subtitle),
                        icon = LocusIcons.Waveform,
                        enabled = anyRecognizer,
                    )
                }
            }
        }
        languageSection(voice.listenInAppLanguage, anyRecognizer) { on -> onChange { it.copy(listenInAppLanguage = on) } }
        recognizerSection(voice.recognizer, apps, anyRecognizer) { id -> onChange { it.copy(recognizer = id) } }
        pauseSection(voice.pause, anyRecognizer) { pause -> onChange { it.copy(pause = pause) } }
        item {
            SectionNote(
                stringResource(
                    when {
                        // The section above says who hears it.
                        voice.recognizer.isNotBlank() -> R.string.settings_voice_note_none
                        onDevice -> R.string.settings_voice_note_on_device
                        anyRecognizer -> R.string.settings_voice_note_service
                        else -> R.string.settings_voice_note_none
                    },
                ),
                NotePadding,
            )
        }
    }
}

/** The language voice mode and dictation listen in: the recognizer's own, or Locus's (docs/design/voice-mode.md, "The language it listens in"). */
private fun LazyListScope.languageSection(inAppLanguage: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    item { SectionLabel(stringResource(R.string.settings_voice_language_title), Modifier.setting(Setting.ListenLanguage), large = true) }
    item {
        JoinedList {
            piece {
                RadioRow(
                    stringResource(R.string.settings_voice_language_phone_title), selected = !inAppLanguage, onSelect = { onChange(false) },
                    subtitle = stringResource(R.string.settings_voice_language_phone_subtitle), subtitleMaxLines = Int.MAX_VALUE, titleMaxLines = 3, enabled = enabled,
                )
            }
            piece {
                RadioRow(
                    stringResource(R.string.settings_voice_language_app_title), selected = inAppLanguage, onSelect = { onChange(true) },
                    subtitle = stringResource(R.string.settings_voice_language_app_subtitle), subtitleMaxLines = Int.MAX_VALUE, titleMaxLines = 3, enabled = enabled,
                )
            }
        }
    }
    item { SectionNote(stringResource(R.string.settings_voice_language_note), NotePadding) }
}

/**
 * The app that turns speech into text for voice mode and dictation (docs/design/voice-mode.md, "The app that listens"): the
 * phone's, or one the user installed. A [chosen] one that is gone stays listed, off, so the page says why nothing listens.
 */
private fun LazyListScope.recognizerSection(chosen: String, apps: List<RecognizerApp>, enabled: Boolean, onChoose: (String) -> Unit) {
    item { SectionLabel(stringResource(R.string.settings_voice_app_title), Modifier.setting(Setting.ListenApp), large = true) }
    item {
        JoinedList {
            piece {
                RadioRow(
                    stringResource(R.string.settings_voice_app_auto_title), selected = chosen.isBlank(), onSelect = { onChoose("") },
                    subtitle = stringResource(R.string.settings_voice_app_auto_subtitle), subtitleMaxLines = Int.MAX_VALUE, titleMaxLines = 3, enabled = enabled || chosen.isNotBlank(),
                )
            }
            apps.forEach { app ->
                piece {
                    RadioRow(
                        app.name, selected = app.id == chosen, onSelect = { onChoose(app.id) },
                        // Two of them may share a name.
                        subtitle = app.packageName, subtitleMaxLines = 2, titleMaxLines = 3,
                    )
                }
            }
            if (chosen.isNotBlank() && apps.none { it.id == chosen }) {
                piece {
                    RadioRow(
                        chosen.substringBefore('/'), selected = true, onSelect = {},
                        subtitle = stringResource(R.string.settings_voice_app_gone), subtitleMaxLines = Int.MAX_VALUE, titleMaxLines = 3, enabled = false,
                    )
                }
            }
        }
    }
    item { SectionNote(stringResource(R.string.settings_voice_app_note), NotePadding) }
}

/** When what is said in voice mode goes: at the first pause, after a longer one, or at a tap (docs/design/voice-mode.md, "Pausing to think"). */
private fun LazyListScope.pauseSection(pause: VoicePause, enabled: Boolean, onChange: (VoicePause) -> Unit) {
    item { SectionLabel(stringResource(R.string.settings_voice_pause_title), Modifier.setting(Setting.WhenToSend), large = true) }
    item {
        JoinedList {
            VoicePause.entries.forEach { choice ->
                piece {
                    RadioRow(
                        stringResource(choice.title), selected = choice == pause, onSelect = { onChange(choice) },
                        subtitle = stringResource(choice.subtitle), subtitleMaxLines = Int.MAX_VALUE, enabled = enabled,
                    )
                }
            }
        }
    }
    item { SectionNote(stringResource(R.string.settings_voice_pause_note), NotePadding) }
}

private val VoicePause.title: Int
    get() = when (this) {
        VoicePause.QUICK -> R.string.settings_voice_pause_quick_title
        VoicePause.LONGER -> R.string.settings_voice_pause_longer_title
        VoicePause.TAP -> R.string.settings_voice_pause_tap_title
    }

private val VoicePause.subtitle: Int
    get() = when (this) {
        VoicePause.QUICK -> R.string.settings_voice_pause_quick_subtitle
        VoicePause.LONGER -> R.string.settings_voice_pause_longer_subtitle
        VoicePause.TAP -> R.string.settings_voice_pause_tap_subtitle
    }
