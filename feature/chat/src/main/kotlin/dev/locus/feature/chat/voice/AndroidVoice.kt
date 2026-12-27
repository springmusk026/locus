package dev.locus.feature.chat.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import dev.locus.feature.chat.SpeechOut
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Which recognizer voice mode uses, for the screen to say (docs/design/voice-mode.md, Privacy). */
internal data class VoiceEngine(val label: String, val onDevice: Boolean, val note: String)

/**
 * Android's [SpeechRecognizer] as [VoiceEars]. The on-device recognizer (API 31+) when the phone has
 * one; otherwise the system recognizer, asked to stay offline ([RecognizerIntent.EXTRA_PREFER_OFFLINE])
 * and, if it can't, allowed to use its service; in [language], when one of them has it ([EarsRoute]). Must be used
 * on the main thread, as SpeechRecognizer requires. No audio is kept: the recognizer gets the microphone, Locus gets
 * only text, which goes to [listener].
 */
internal class SystemEars(private val context: Context, private val words: VoiceWords, private val listener: () -> EarsListener?) : VoiceEars {

    private var recognizer: SpeechRecognizer? = null
    private var onDevice = false
    private val route = EarsRoute(::onDeviceAvailable, systemAvailable = { SpeechRecognizer.isRecognitionAvailable(context) })
    private var active = false

    /** This session is asked to sit through pauses ([VoiceEars.listen]). */
    private var patient = false

    /** This session's start, and whether the recognizer said it is ready: words before that are an older session's. */
    private var startedAt = 0L
    private var ready = false

    private val _engine = MutableStateFlow(describe())
    val engine: StateFlow<VoiceEngine> = _engine

    /** The language to listen in, as a BCP 47 tag, from the next session on; null leaves it to the recognizer. */
    var language: String? = null
        set(value) {
            field = value
            // The next session may be another recognizer's; one that is listening now goes on.
            if (!route.ask(value)) return
            if (active) _engine.value = describe() else reroute()
        }

    override fun listen() = listen(patient = false)

    override fun listen(patient: Boolean) {
        this.patient = patient
        start()
    }

    private fun start() {
        if (recognizer != null && onDevice != route.onDevice) destroy()
        val r = recognizer ?: create() ?: run {
            listener()?.hearFailed(HearError.Failed(words.noRecognizer, VoiceFix.SPEECH_SETTINGS))
            return
        }
        // One session at a time: a new one replaces any still open.
        if (active) runCatching { r.cancel() }
        active = true
        ready = false
        startedAt = SystemClock.elapsedRealtime()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        if (patient) intent.sitThroughPauses()
        route.language?.let { intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, it) }
        if (!onDevice && route.preferOffline) intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        runCatching { r.startListening(intent) }.onFailure {
            active = false
            listener()?.hearFailed(HearError.Failed(words.couldNotStart))
        }
    }

    override fun stop() {
        if (active) runCatching { recognizer?.stopListening() }
    }

    override fun cancel() {
        active = false
        runCatching { recognizer?.cancel() }
    }

    fun destroy() {
        active = false
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun create(): SpeechRecognizer? {
        val useOnDevice = route.onDevice
        val r = runCatching {
            if (useOnDevice && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            else if (SpeechRecognizer.isRecognitionAvailable(context)) SpeechRecognizer.createSpeechRecognizer(context)
            else null
        }.getOrNull() ?: return null
        onDevice = useOnDevice
        r.setRecognitionListener(callbacks)
        recognizer = r
        _engine.value = describe()
        return r
    }

    private fun onDeviceAvailable(): Boolean =
        Build.VERSION.SDK_INT >= 31 && runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

    private fun describe(): VoiceEngine {
        val engine = when {
            route.onDevice -> VoiceEngine(words.onDevice, true, words.onDeviceNote)
            route.preferOffline -> VoiceEngine(systemRecognizerName() ?: words.systemRecognizer, false, words.preferOfflineNote)
            else -> VoiceEngine(systemRecognizerName() ?: words.systemRecognizer, false, words.onlineNote)
        }
        return if (route.languageRefused) engine.copy(note = "${engine.note} ${words.otherLanguageNote}") else engine
    }

    /** The recognizer [route] names now, from the next [start] on. */
    private fun reroute() {
        if (recognizer != null && onDevice != route.onDevice) destroy()
        _engine.value = describe()
    }

    /** The default recognition service's app name, when Android says which it is. */
    private fun systemRecognizerName(): String? = runCatching {
        val flat = Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
        val component = flat?.let(ComponentName::unflattenFromString)
        val pm = context.packageManager
        val pkg = component?.packageName ?: pm.queryIntentServices(Intent("android.speech.RecognitionService"), PackageManager.MATCH_DEFAULT_ONLY)
            .firstOrNull()?.serviceInfo?.packageName
        pkg?.let { pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString() }
    }.getOrNull()

    private val callbacks = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            ready = true
        }

        override fun onBeginningOfSpeech() {
            if (active) listener()?.heardSpeech()
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onRmsChanged(rmsdB: Float) {
            // Roughly -2 dB (quiet) to 10 dB (speech) on common recognizers; there's no guarantee it's called at all.
            if (active) listener()?.heardLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!active || stale) return
            first(partialResults)?.let { listener()?.heardPartial(it) }
        }

        override fun onResults(results: Bundle?) {
            if (!active || stale) return
            active = false
            listener()?.heard(first(results).orEmpty())
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            if (!active || stale) return
            first(segmentResults)?.let { listener()?.heardSegment(it) }
        }

        override fun onEndOfSegmentedSession() {
            if (!active || stale) return
            active = false
            listener()?.heardEnd()
        }

        override fun onError(error: Int) {
            if (!active) return
            active = false
            // Not available offline, or the language isn't there: the next one that may do it, and the screen says so.
            if (route.next(error, onDevice, ready)) {
                reroute()
                start()
                return
            }
            listener()?.hearFailed(hearError(error, words))
        }
    }

    /**
     * Words already on their way when their session was cancelled still arrive, and would count for the session that
     * replaced it. Nobody is recognized this soon after a start, before the recognizer is even ready.
     */
    private val stale: Boolean get() = !ready && SystemClock.elapsedRealtime() - startedAt < STALE_MS

    private companion object {
        const val STALE_MS = 300L
    }
}

private fun first(bundle: Bundle?): String? = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

/** The recognizer's own ways to wait; "depending on the recognizer implementation, these values may have no effect". */
private fun Intent.sitThroughPauses() {
    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, VoiceTurn.PAUSE_MS)
    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, VoiceTurn.PAUSE_MS)
    // One session that gives its words in parts: the microphone stays open between them.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
    }
}

/**
 * The system [TextToSpeech] engine as [VoiceMouth], with assistant audio attributes ([AudioAttributes.USAGE_ASSISTANT]:
 * on Android 17 its own volume stream) and the speed from Settings → Voice. Callbacks arrive on
 * binder threads ([UtteranceProgressListener]), so they're posted to the main thread.
 */
internal class SystemMouth(
    private val context: Context,
    private val words: VoiceWords,
    /** The app's language: voice mode's own words are in it, so the voice speaks it when the engine has it. */
    private val language: java.util.Locale?,
    private val session: () -> VoiceSession?,
) : VoiceMouth {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: Pair<String, Int>? = null

    /** The utterance an engine that stopped working was replaced for: once each. */
    private var replacedFor: Int? = null
    var rate: Float = 1f

    /** The last chunk of each utterance, by the id voice mode gave it. */
    private val lastChunk = HashMap<String, Int>()

    /** For an engine that dies after it took a text: it calls nobody then. */
    private val watchdog = SpeechWatchdog(main)

    override fun speak(text: String, id: Int) {
        val engine = tts ?: create()
        if (!ready) {
            pending = text to id
            return
        }
        say(engine, text, id)
    }

    override fun stop() {
        pending = null
        lastChunk.clear()
        watchdog.stop()
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }

    private fun create(): TextToSpeech {
        var created: TextToSpeech? = null
        created = TextToSpeech(context.applicationContext) { status ->
            main.post {
                val engine = created ?: return@post
                // Voice mode closed, or another engine took over, before this one answered.
                if (tts !== engine) return@post
                if (status != TextToSpeech.SUCCESS || engine.engines.isEmpty()) {
                    val waiting = pending
                    // It never becomes ready: the next text gets a new one, which finds an engine installed meanwhile.
                    shutdown()
                    if (waiting != null) session()?.speakFailed(waiting.second, words.noEngine, VoiceFix.TTS_SETTINGS)
                    return@post
                }
                engine.setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                )
                engine.setOnUtteranceProgressListener(Progress(engine))
                // The engine's default voice otherwise, which follows the phone, not Locus's own language.
                language?.takeIf { runCatching { engine.isLanguageAvailable(it) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED) >= TextToSpeech.LANG_AVAILABLE }
                    ?.let { runCatching { engine.setLanguage(it) } }
                ready = true
                pending?.let { (text, id) ->
                    pending = null
                    say(engine, text, id)
                }
            }
        }
        tts = created
        return created
    }

    private fun say(engine: TextToSpeech, text: String, id: Int) {
        engine.setSpeechRate(rate)
        lastChunk.clear()
        // The only way to the engine: cleaned whole, then cut and queued (SpeechOut).
        val taken = SpeechOut.say(engine, text, words.speech.secret, "voice-$id") { last -> lastChunk[last] = id }
        if (taken) watchdog.watch(engine::isSpeaking) { replace(text, id) } else replace(text, id)
    }

    /** The engine's process ended or was updated, and it says nothing more: a new one says the whole [text], once. */
    private fun replace(text: String, id: Int) {
        shutdown()
        if (replacedFor == id) {
            session()?.speakFailed(id, words.couldNotSpeak)
            return
        }
        replacedFor = id
        pending = text to id
        create()
    }

    /**
     * What [engine] says about the utterance being said. Utterance ids repeat when a text is said again by a new engine,
     * so a late word from the one it replaced is told apart by the engine.
     */
    private inner class Progress(private val engine: TextToSpeech) : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = current(utteranceId) { watchdog.heard() }

        override fun onDone(utteranceId: String?) = current(utteranceId) { id ->
            if (lastChunk.remove(utteranceId) == null) return@current watchdog.heard()
            watchdog.stop()
            session()?.spoken(id)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)

        override fun onError(utteranceId: String?, errorCode: Int) = current(utteranceId) { id ->
            watchdog.stop()
            session()?.speakFailed(
                id,
                if (errorCode == TextToSpeech.ERROR_NOT_INSTALLED_YET) words.voiceDownloading else words.couldNotSpeak,
            )
        }

        /** Runs [then] on the main thread, with voice mode's id, when [utteranceId] is a chunk of what is being said now. */
        private fun current(utteranceId: String?, then: (Int) -> Unit) {
            val id = utteranceId?.split('-')?.getOrNull(1)?.toIntOrNull() ?: return
            main.post { if (tts === engine && lastChunk.containsValue(id)) then(id) }
        }
    }
}

/**
 * Transient audio focus for the whole voice session ([AudioFocusRequest]): other apps' media pauses
 * while Locus listens and talks. A call takes focus away; voice mode pauses and goes on when it ends.
 * Android 15+ grants focus only to the top app or one with a foreground service, which voice mode is.
 */
internal class VoiceFocus(
    context: Context,
    private val gained: () -> Unit = {},
    /** Focus is locked now (a call): [gained] comes when it ends. */
    private val delayed: (() -> Unit)? = null,
    private val lost: (transient: Boolean) -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setWillPauseWhenDucked(true)
        // During a call focus is locked: the request is granted when the call ends (AUDIOFOCUS_GAIN).
        .setAcceptsDelayedFocusGain(true)
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> lost(false)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> lost(true)
                AudioManager.AUDIOFOCUS_GAIN -> gained()
                // A notification sound: speech isn't ducked by the system, and a ding isn't worth a pause.
                else -> Unit
            }
        }, main)
        .build()

    /** Asks for focus; a call in progress pauses voice mode until it ends. */
    fun request() {
        when (audio?.requestAudioFocus(request)) {
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> delayed?.invoke() ?: lost(true)
            else -> Unit
        }
    }

    fun abandon() {
        audio?.abandonAudioFocusRequest(request)
    }

    companion object {
        /** The focus of voice mode's [session]. */
        fun of(context: Context, session: () -> VoiceSession?) = VoiceFocus(
            context, gained = { session()?.focusGained() }, delayed = { session()?.focusDelayed() },
        ) { transient -> session()?.focusLost(transient) }
    }
}
