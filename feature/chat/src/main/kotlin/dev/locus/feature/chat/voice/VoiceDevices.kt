package dev.locus.feature.chat.voice

import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.SpeechSecrets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What [VoiceSession] speaks and listens with: the phase the screen draws, the microphone's level, and the voice and
 * the recognizer as one turn of a conversation uses them (speaking with an ear open for barge-in, listening once).
 * What to say and when to listen is [VoiceSession]'s.
 */
internal class VoiceDevices(
    private val ears: VoiceEars,
    private val mouth: VoiceMouth,
    private val now: () -> Long,
    private val settings: () -> VoiceSettings,
    words: VoiceWords,
    /** Something was about to be said while another app is in front: [VoiceSession] pauses instead. */
    private val pauseBeforeSpeaking: (String, SpeechKind) -> Unit,
) {
    /** What a credential is said as ([SpeechSecrets]), in the app's language. */
    private val secret = words.speech.secret

    val phaseState = MutableStateFlow<VoicePhase>(VoicePhase.Idle(words.tapToTalk))
    val phase: StateFlow<VoicePhase> = phaseState

    val levelState = MutableStateFlow(0f)

    /** The microphone's level, 0–1, while listening; 0 otherwise. */
    val level: StateFlow<Float> = levelState

    val phaseNow: VoicePhase get() = phaseState.value

    // Speech: what's being said, and what comes after it.
    private var speechId = 0
    var speaking: VoicePhase.Speaking? = null
    var afterSpeech: () -> Unit = {}

    /** Whether the recognizer runs during speech, for barge-in. */
    var bargeListening = false
    var listenStartedAt = 0L

    /** The recognizer was busy: it is asked once more then ([tick]). */
    private var retryAt: Long? = null
    private var bargeRetried = false

    /** How the microphone was last opened ([VoiceEars.listen]). */
    private var micPatient = false

    /** Whether Locus is the app in front ([VoiceSession.inFront]); before the first call, it is. */
    var front = true

    /**
     * A tap to talk made while another app was in front: it listens when Locus is in front, after a reply cut off
     * meanwhile is said again. Kept until the microphone opens ([openMic]).
     */
    var tappedBehind = false

    /** Stops the microphone and the voice, and forgets what was coming next. */
    fun silence() {
        ears.cancel()
        bargeListening = false
        retryAt = null
        if (speaking != null) mouth.stop()
        speaking = null
        afterSpeech = {}
        levelState.value = 0f
    }

    fun heardLevel(level: Float) {
        if (phaseNow is VoicePhase.Listening) levelState.value = level.coerceIn(0f, 1f)
    }

    /** [said]: the words a message goes on from ([VoiceTurn]). */
    fun openMic(purpose: ListenFor, said: String = "", patient: Boolean = false) {
        tappedBehind = false
        phaseState.value = VoicePhase.Listening(said, purpose)
        reopenMic(patient)
    }

    /** One more recognition session, the phase left as it is. [patient]: [VoiceEars.listen]. [later]: after a moment, as the recognizer was busy. */
    fun reopenMic(patient: Boolean = micPatient, later: Boolean = false) {
        micPatient = patient
        retryAt = if (later) now() + BUSY_RETRY_MS else null
        if (later) return
        levelState.value = 0f
        listenStartedAt = now()
        ears.listen(patient)
    }

    /**
     * Says [text], then [then]; [ear]: listens for barge-in meanwhile (when that's on and it isn't a notice). Credentials
     * are taken out first ([SpeechSecrets]), so the caption, a reply said again after a pause, the comparison with what
     * the microphone hears over it and the voice all have the same cleaned text.
     */
    fun speak(text: String, kind: SpeechKind, ear: Boolean = true, then: () -> Unit) {
        val said = SpeechSecrets.clean(text, secret)
        if (!front) return pauseBeforeSpeaking(said, kind)
        val id = ++speechId
        val saying = VoicePhase.Speaking(said, kind)
        speaking = saying
        afterSpeech = then
        bargeAnswered()
        phaseState.value = saying
        mouth.speak(said, id)
        // Short notices aren't worth an open microphone.
        if (ear && settings().interruptByVoice && kind != SpeechKind.NOTICE) listenDuringSpeech()
    }

    fun listenDuringSpeech() {
        if (!front) return
        bargeListening = true
        listenStartedAt = now()
        ears.listen()
    }

    /** The recognizer works (it heard something, or silence): a busy one later is tried once again. */
    fun bargeAnswered() {
        retryAt = null
        bargeRetried = false
    }

    /**
     * The recognizer was busy during speech. It is tried once more after a moment ([tick]); busy again, and only a tap
     * interrupts what is being said.
     */
    fun bargeBusy() {
        if (bargeRetried) return
        bargeRetried = true
        retryAt = now() + BUSY_RETRY_MS
    }

    fun tick() {
        val due = retryAt?.let { now() >= it } ?: false
        if (!due) return
        retryAt = null
        when {
            phaseNow is VoicePhase.Listening -> reopenMic()
            speaking != null && settings().interruptByVoice -> listenDuringSpeech()
        }
    }

    /** The voice finished saying utterance [id]. */
    fun spoken(id: Int) {
        if (id != speechId || speaking == null) return
        speaking = null
        retryAt = null
        if (bargeListening) {
            bargeListening = false
            ears.cancel()
        }
        val then = afterSpeech
        afterSpeech = {}
        then()
    }

    /** The voice couldn't say utterance [id]. */
    fun speakFailed(id: Int, message: String, fix: VoiceFix = VoiceFix.RETRY) {
        if (id != speechId || speaking == null) return
        silence()
        phaseState.value = VoicePhase.Failed(message, fix)
    }

    private companion object {
        /** Right after a session, recognizers answer "busy". */
        const val BUSY_RETRY_MS = 250L
    }
}
