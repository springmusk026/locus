package dev.locus.feature.chat

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import dev.locus.core.data.speech.VoiceFocus
import dev.locus.core.designsystem.LocalAppInFront
import dev.locus.core.designsystem.rememberLocusHaptics
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.voice.MicTurn
import dev.locus.feature.chat.voice.SystemEars
import dev.locus.feature.chat.voice.VoiceEars
import dev.locus.feature.chat.voice.VoiceWords
import dev.locus.feature.chat.voice.openAppSettings
import dev.locus.feature.chat.voice.recognizerLanguage
import dev.locus.feature.chat.voice.rememberVoiceWords
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** The words the phone's own dictation screen heard; null when nothing was. */
internal fun dictatedText(result: ActivityResult): String? = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()

/** The phone's own dictation screen, free-form; in [language] (a BCP 47 tag), or null for the recognizer's own. */
internal fun speechIntent(language: String? = null): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .apply { if (language != null) putExtra(RecognizerIntent.EXTRA_LANGUAGE, language) }

/** Whether the recognizer failed with [resultCode] after it was asked for a language: worth asking once more without. */
internal fun dictationRefused(resultCode: Int): Boolean =
    resultCode == RecognizerIntent.RESULT_CLIENT_ERROR || resultCode == RecognizerIntent.RESULT_SERVER_ERROR

/**
 * Settings → Voice → the language to listen for: Locus's own as recognizers name it when [inAppLanguage], else null,
 * which leaves it to the recognizer.
 */
@Composable
internal fun listeningLanguage(inAppLanguage: Boolean): String? {
    val locales = LocalResources.current.configuration.locales
    return remember(inAppLanguage, locales) {
        if (!inAppLanguage) return@remember null
        val phone = Resources.getSystem().configuration.locales
        recognizerLanguage(locales[0], List(phone.size()) { phone[it] })
    }
}

/**
 * The phone's own dictation screen, for a phone where no recognizer works in place: the returned call opens it, and what it
 * heard goes to [onWords]. One that fails when asked for Locus's language ([listeningLanguage]) is asked again at once
 * without one, and from then on.
 */
@Composable
internal fun rememberSpeechScreen(inAppLanguage: Boolean, onWords: (String) -> Unit): () -> Unit {
    val language = listeningLanguage(inAppLanguage)
    // Saved: the recognizer's screen covers Locus, which may be recreated meanwhile.
    var asked by rememberSaveable { mutableStateOf(false) }
    var refused by rememberSaveable(language) { mutableStateOf(false) }
    val again = remember { mutableStateOf<() -> Unit>({}) }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (asked && dictationRefused(result.resultCode)) {
            refused = true
            again.value()
        } else {
            dictatedText(result)?.let(onWords)
        }
    }
    val aloud = LocalReadAloud.current
    val launch = { with: String? ->
        // It has the microphone, and would write down what is read.
        aloud?.stop()
        asked = with != null
        runCatching { speech.launch(speechIntent(with)) }
        Unit
    }
    again.value = { launch(null) }
    return { launch(language.takeIf { !refused }) }
}

/** The message box as dictation writes into it: the box itself and what keeps it in step with its caller's text. */
@Stable
internal class DictationBox(
    private val box: TextFieldState,
    private val sync: ComposerTextSync,
    /** The caller's text as it is now, which may be newer than what the box shows; null: the caller sets none by itself. */
    private val callerText: (() -> String)?,
    private val onTextChange: (String) -> Unit,
) {
    /** Puts [words] at the cursor. What was typed meanwhile, or given back to the box, stays. */
    fun insert(words: String) {
        val caller = callerText?.invoke()
        if (caller != null && sync.waiting(caller, box.text.toString())) box.setTextAndPlaceCursorAtEnd(caller)
        val (at, piece) = dictatedPiece(box.text.toString(), box.selection, words)
        box.edit {
            val moved = selection.max <= at && selection.collapsed
            replace(at, at, piece)
            if (moved) selection = TextRange(at + piece.length)
        }
        val now = box.text.toString()
        sync.report(now)
        onTextChange(now)
    }
}

/** [SystemEars] with audio focus and dictation's turn at the microphone, let go of between dictations. */
private class SystemDictationMic(
    context: Context,
    words: VoiceWords,
    private val app: () -> String,
    private val language: () -> String?,
    private val dictation: () -> Dictation?,
    private val ears: SystemEars = SystemEars(context, words) { dictation()?.listener },
) : DictationMic, VoiceEars by ears {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = VoiceFocus(context, delayed = { dictation()?.focusLost(transient = false) }) { transient -> dictation()?.focusLost(transient) }

    override val inCall: Boolean
        get() = audio?.mode.let { it == AudioManager.MODE_IN_CALL || it == AudioManager.MODE_IN_COMMUNICATION }

    override fun take() {
        MicTurn.take { dictation()?.finish() }
        ears.app = app()
        ears.language = language()
        focus.request()
    }

    override fun release() {
        ears.destroy()
        focus.abandon()
        MicTurn.release()
    }
}

/** What [DictationStrip]'s buttons do. */
@Immutable
internal class DictationActions(
    val onStop: () -> Unit = {},
    val onAgain: () -> Unit = {},
    /** Allow the microphone: Android's question, or Locus's settings once it asks no more. */
    val onAllow: () -> Unit = {},
    /** The phone's own dictation screen, which needs no permission; null where there is none. */
    val onPhoneScreen: (() -> Unit)? = null,
    val onDismiss: () -> Unit = {},
)

/** Dictation as a composer uses it ([rememberComposerDictation]). */
@Stable
internal class ComposerDictation(
    /** The phone can turn speech into text, here or on its own screen. */
    val available: Boolean,
    stateHeld: State<DictationState>,
    private val dictation: Dictation,
    /** Starts listening, asking for the microphone first, or opens the phone's own dictation screen. */
    val start: () -> Unit,
    val actions: DictationActions,
) {
    val state: DictationState by stateHeld
    val listening: Boolean get() = state is DictationState.Listening

    /** What is being said and isn't in the box yet: Send takes it along. */
    val partial: String get() = (state as? DictationState.Listening)?.partial.orEmpty()

    /** Puts [partial] in the box and stops. False: it wasn't listening. */
    fun finish(): Boolean {
        val was = dictation.on
        dictation.finish()
        return was
    }
}

/** Whether a recognizer can be used in place, and whether the phone has a dictation screen of its own. */
private class SpeechOnPhone(context: Context) {
    val inPlace = SpeechRecognizer.isRecognitionAvailable(context) ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false))
    val screen = speechIntent().resolveActivity(context.packageManager) != null
}

private fun micAllowed(context: Context) = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/**
 * Dictation into a message box or a card's answer field (docs/design/voice-mode.md, "Dictation in the message box"): each
 * final part goes to [insert]. It listens as [voice] says (Settings → Voice), only while the box is on screen and Locus is
 * the app in front, and goes on after a rotation.
 */
@Composable
internal fun rememberComposerDictation(voice: VoiceSettings, insert: (String) -> Unit): ComposerDictation {
    val context = LocalContext.current
    val phone = remember { SpeechOnPhone(context) }
    val put by rememberUpdatedState(insert)
    val openScreen by rememberUpdatedState(rememberSpeechScreen(voice.listenInAppLanguage) { put(it) })
    // The recognizer failed for good: the phone's own screen from then on, until the chat is reopened.
    val screenOnly = rememberSaveable(voice.recognizer) { mutableStateOf(!phone.inPlace) }
    // Not instead of an app the user chose: the phone's screen may be another app's, which would hear them unasked.
    val instead by rememberUpdatedState(phone.screen && voice.recognizer.isBlank())
    val dictation = rememberDictation(voice, insert = { put(it) }) {
        if (instead) {
            screenOnly.value = true
            openScreen()
        }
        instead
    }
    val wanted = startWhenInFront(dictation)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) wanted.value = true else dictation.show(DictationState.NeedsMic)
    }
    val start = {
        dictation.show(DictationState.Off)
        when {
            dictation.on -> Unit
            screenOnly.value && phone.screen -> openScreen()
            micAllowed(context) -> wanted.value = true
            else -> permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val activity = LocalActivity.current
    val state = dictation.state.collectAsState()
    val actions = DictationActions(
        onStop = dictation::stop,
        onAgain = start,
        // Refused twice, Android asks no more: only its settings can allow it.
        onAllow = { if (activity?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.RECORD_AUDIO) } == true) start() else openAppSettings(context) },
        onPhoneScreen = if (phone.screen) ({ dictation.show(DictationState.Off); openScreen() }) else null,
        onDismiss = { dictation.show(DictationState.Off) },
    )
    WhileListening(state.value, dictation)
    return ComposerDictation(phone.inPlace || phone.screen, state, dictation, start, actions)
}

/** The [Dictation] with its recognizer, for as long as the composer is there. */
@Composable
private fun rememberDictation(voice: VoiceSettings, insert: (String) -> Unit, elsewhere: () -> Boolean): Dictation {
    val context = LocalContext.current.applicationContext
    val words = rememberVoiceWords()
    val interrupted = stringResource(R.string.chat_dictation_interrupted)
    val language = rememberUpdatedState(listeningLanguage(voice.listenInAppLanguage))
    val app = rememberUpdatedState(voice.recognizer)
    val other by rememberUpdatedState(elsewhere)
    val put by rememberUpdatedState(insert)
    return remember {
        var holder: Dictation? = null
        val mic = SystemDictationMic(context, words, { app.value }, { language.value }, { holder })
        Dictation(mic, SystemClock::elapsedRealtime, words, interrupted, insert = { put(it) }, elsewhere = { other() }).also { holder = it }
    }
}

/**
 * Stops [dictation] when Locus is left or isn't in front any more, its words kept. Setting the returned state starts it, as
 * soon as Locus is in front (the Voice shortcut asks while Locus is still opening). A rotation starts it again, unless Stop was tapped.
 */
@Composable
private fun startWhenInFront(dictation: Dictation): MutableState<Boolean> {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val front = LocalAppInFront.current
    // Kept over a rotation only: the microphone never turns on by itself when the user comes back.
    val wanted = rememberSaveable(saver = Saver(save = { held: MutableState<Boolean> -> held.value.takeIf { activity?.isChangingConfigurations == true } }, restore = { mutableStateOf(it) })) { mutableStateOf(false) }
    DisposableEffect(lifecycle, dictation) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                if (activity?.isChangingConfigurations != true) wanted.value = false else if (dictation.goesOn) wanted.value = true
                dictation.finish()
            }
            // Back from Locus's settings, where it may have been allowed.
            if (event == Lifecycle.Event.ON_RESUME && dictation.state.value == DictationState.NeedsMic && micAllowed(context)) dictation.show(DictationState.Off)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            dictation.finish()
        }
    }
    LaunchedEffect(front, dictation) { snapshotFlow { front.inFront }.collect { if (!it) dictation.finish() } }
    LaunchedEffect(wanted.value) {
        if (wanted.value) {
            lifecycle.withResumed { }
            snapshotFlow { front.inFront }.first { it }
            wanted.value = false
            dictation.start()
        }
    }
    return wanted
}

/** Its clock and the screen kept on while the microphone is, and a short vibration when that goes off by itself. */
@Composable
private fun WhileListening(state: DictationState, dictation: Dictation) {
    val listening = state is DictationState.Listening
    LaunchedEffect(listening) {
        while (listening) {
            delay(Dictation.TICK_MS)
            dictation.tick()
        }
    }
    if (listening) Spacer(Modifier.keepScreenOn())
    val haptics = rememberLocusHaptics()
    LaunchedEffect(state) { if (state is DictationState.Stopped) haptics.reject() }
}

/**
 * [onSend] with what is being said: dictation ends, its last words go into the box, and the message goes with them once the
 * composer has them.
 */
@Composable
internal fun rememberDictatedSend(dictation: ComposerDictation, onSend: () -> Unit): () -> Unit {
    var due by remember { mutableStateOf(false) }
    val send by rememberUpdatedState(onSend)
    LaunchedEffect(due) {
        if (due) {
            due = false
            send()
        }
    }
    return { if (dictation.finish()) due = true else send() }
}
