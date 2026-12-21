package dev.locus.feature.chat.voice

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.SpeechText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The speech recognizer, as voice mode uses it. Results come back through [VoiceSession]'s `heard…` calls. */
internal interface VoiceEars {
    /** Starts one recognition session (it ends by itself after the speaker pauses). */
    fun listen()

    /** Stops listening and delivers what was heard so far. */
    fun stop()

    /** Stops listening and drops what was heard. */
    fun cancel()
}

/** Text-to-speech, as voice mode uses it. Completion comes back through [VoiceSession.spoken]. */
internal interface VoiceMouth {
    fun speak(text: String, id: Int)
    fun stop()
}

/** The chat's agent: the same [send] the composer uses (it queues a mid-task note while a task runs, and answers an open question). */
internal interface VoiceAgent {
    fun send(text: String)
    fun answer(callId: String, approved: Boolean)
}

/** Why a recognition session ended without words. Mapped from SpeechRecognizer's codes by [hearError]. */
internal sealed interface HearError {
    /** Nothing was said (no match, or speech timeout). */
    data object NoSpeech : HearError
    data object Busy : HearError
    data object Permission : HearError

    /**
     * The recognizer gave up without a reason it names (ERROR_CLIENT, what it reports when it heard
     * nothing it could use): not a fault, so voice mode waits for a tap instead of saying it failed.
     */
    data object NothingHeard : HearError
    data class Failed(val message: String, val fix: VoiceFix = VoiceFix.RETRY) : HearError
}

/** What the person can do about a [VoicePhase.Failed]; the screen shows it as a button. */
internal enum class VoiceFix {
    /** Tap to try again: nothing to change first. */
    RETRY,

    /** Allow the microphone in Locus's app settings. */
    MIC_PERMISSION,

    /** Install or set up speech recognition (a recognizer, a language) in Android's settings. */
    SPEECH_SETTINGS,

    /** Something on the chat screen needs an answer first: go back to it. */
    CHAT,
}

/** What the chat is doing, as voice mode needs it; built from the chat's state by [voiceView]. */
internal data class VoiceAgentView(
    val running: Boolean = false,
    /** The approval to answer now (the oldest). */
    val approval: ApprovalRequest? = null,
    /** The agent's open question (`ask_user`), as speech, and its call id. */
    val question: String? = null,
    val questionId: String? = null,
    /** The latest reply in the chat (key and Markdown). */
    val replyKey: String? = null,
    val replyText: String? = null,
    val activeTool: String? = null,
    val error: String? = null,
)

/** Why voice mode paused: what may resume it without a tap. */
private enum class PauseCause {
    /** A call or another app's short sound: back when audio focus is. */
    FOCUS_TRANSIENT,

    /** Another app's audio for good: a tap. */
    FOCUS,

    /** Locus left the screen: a tap. */
    BACKGROUND,

    /** Another app is in front, Locus still on screen: back when Locus is in front. */
    BEHIND,
}

/** What voice mode is listening for. */
internal enum class ListenFor { MESSAGE, APPROVAL, CONFIRM }

/** What voice mode is saying. */
internal enum class SpeechKind { REPLY, STATUS, PROMPT, NOTICE }

/** What voice mode is doing; the screen draws this. */
internal sealed interface VoicePhase {
    /** Waiting for a tap to talk ([hint] says so). */
    data class Idle(val hint: String) : VoicePhase

    /** The microphone is on. [partial] is what has been recognised so far. */
    data class Listening(val partial: String, val purpose: ListenFor) : VoicePhase

    /** The agent is working; [status] is what it's doing. Tapping talks to it (a mid-task note). */
    data class Working(val status: String) : VoicePhase

    data class Speaking(val text: String, val kind: SpeechKind) : VoicePhase

    /** An approval only a tap can answer, and why. */
    data class TapApproval(val request: ApprovalRequest, val reason: String) : VoicePhase

    data class Paused(val reason: String) : VoicePhase

    /** Something stopped the loop; tapping tries again, and [fix] says what else helps. */
    data class Failed(val message: String, val fix: VoiceFix = VoiceFix.RETRY) : VoicePhase

    data object Ended : VoicePhase
}

/**
 * Voice mode's loop (docs/design/voice-mode.md): listen, send to the chat's agent, speak the reply,
 * listen again; with barge-in, approvals by voice for plain Ask-level requests only, mid-task notes,
 * spoken status, and pauses for audio focus and the background. Pure and single-threaded: the Android
 * adapters call it on the main thread, tests call it directly with fakes and a fake clock.
 */
internal class VoiceSession(
    private val ears: VoiceEars,
    private val mouth: VoiceMouth,
    private val agent: VoiceAgent,
    private val now: () -> Long,
    var settings: VoiceSettings = VoiceSettings(),
    /** What voice mode says and shows, in the app's language ([voiceWords]); English by default. */
    private val words: VoiceWords = VoiceWords(),
) {
    private val _phase = MutableStateFlow<VoicePhase>(VoicePhase.Idle(words.tapToTalk))
    val phase: StateFlow<VoicePhase> = _phase

    private val _level = MutableStateFlow(0f)

    /** The microphone's level, 0–1, while listening; 0 otherwise. */
    val level: StateFlow<Float> = _level

    private var view = VoiceAgentView()
    private var started = false

    // The turn voice mode is waiting on: speak the first reply after [baseline].
    private var awaitingReply = false
    private var baseline: String? = null
    private var runEndedAt: Long? = null

    // Whether the run for what was sent has been seen (so an earlier run's error isn't read as this one's).
    private var sawRun = false
    private var sentAt = 0L

    // Approvals: the one being handled, whether "allow" was heard, and how many unclear answers.
    private var approvalId: String? = null
    private var confirming = false
    private var unclear = 0

    private var questionId: String? = null

    // Spoken status, at most every [STATUS_GAP_MS], and only when it changes.
    private var statusLabel: String? = null
    private var statusAt = 0L

    // Speech: what's being said, and what comes after it.
    private var speechId = 0
    private var speaking: VoicePhase.Speaking? = null
    private var afterSpeech: () -> Unit = {}

    /** Whether the recognizer runs during speech, for barge-in. */
    private var bargeListening = false

    private var busyRetried = false
    private var listenStartedAt = 0L
    private var lastHeardAt = 0L

    /** Why the session is paused, while it is: which event may resume it by itself. */
    private var pausedFor: PauseCause? = null

    /** Whether Locus is the app in front ([inFront]); before the first call, it is. */
    private var front = true

    /**
     * A tap to talk made while another app was in front: it listens when Locus is in front ([resume]), after a reply
     * cut off meanwhile is said again. Kept until the microphone opens ([listen]).
     */
    private var tappedBehind = false

    /** A reply interrupted by a pause, said again on resume. */
    private var interrupted: VoicePhase.Speaking? = null

    private val phaseNow: VoicePhase get() = _phase.value

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        if (started) return
        started = true
        lastHeardAt = now()
        // A task already running when voice mode opens: say its reply when it ends.
        if (view.running) {
            awaitingReply = true
            sawRun = true
            baseline = view.replyKey
        }
        // Opened (or recreated) while another app is in front: the microphone waits for Locus to be in front.
        if (front) next() else pause(words.pausedBehind, PauseCause.BEHIND)
    }

    /** The Stop button, or leaving the screen. The agent's task goes on in the chat. */
    fun end() {
        if (phaseNow == VoicePhase.Ended) return
        silence()
        _phase.value = VoicePhase.Ended
    }

    /** Audio focus lost: a call, or another app's audio. [transient]: it comes back by itself. */
    fun focusLost(transient: Boolean) {
        // A speech recognizer may take audio focus itself as it starts listening: that is our own
        // microphone, not a call. A loss later than that is someone else's.
        if (transient && (phaseNow is VoicePhase.Listening || bargeListening) && now() - listenStartedAt < RECOGNIZER_FOCUS_MS) return
        pauseForFocus(transient)
    }

    private fun pauseForFocus(transient: Boolean) =
        pause(if (transient) words.pausedTransient else words.pausedFocus, if (transient) PauseCause.FOCUS_TRANSIENT else PauseCause.FOCUS)

    fun focusGained() {
        if (phaseNow is VoicePhase.Paused && pausedFor == PauseCause.FOCUS_TRANSIENT) resume()
    }

    /** Locus left the screen: no listening in the background. */
    fun backgrounded() = pause(words.pausedBackground, PauseCause.BACKGROUND)

    /**
     * Whether Locus is the app in front: the top resumed activity (docs/design/adaptive-ready-tier3.md). In split
     * screen or a desktop window another app can be in front while Locus stays on screen and resumed; then the
     * microphone and the voice stop, and both go on by themselves once Locus is in front again.
     */
    fun inFront(inFront: Boolean) {
        front = inFront
        if (!started) return
        // Waiting for a tap, the microphone and the voice are off already: that wait stays as it is, and [listen] and
        // [speak] pause instead while another app is in front (an agent update can't turn the microphone on).
        if (!inFront) { if (!waitingForTap()) pause(words.pausedBehind, PauseCause.BEHIND) }
        else if (phaseNow is VoicePhase.Paused && pausedFor == PauseCause.BEHIND) resume()
    }

    /** Idle, a failure or an approval only a tap answers: nothing listens or speaks until the person acts. */
    private fun waitingForTap(): Boolean = phaseNow.let { it is VoicePhase.Idle || it is VoicePhase.Failed || it is VoicePhase.TapApproval }

    /**
     * Something was about to be said while another app is in front: pause instead, so it's said when Locus is in
     * front again. A reply or a notice is kept and said then; an approval or a question is asked again from the start.
     */
    private fun pauseBeforeSpeaking(text: String, kind: SpeechKind) {
        when {
            kind == SpeechKind.REPLY || kind == SpeechKind.NOTICE -> interrupted = VoicePhase.Speaking(text, kind)
            kind == SpeechKind.PROMPT && approvalId == null -> questionId = null
            else -> Unit
        }
        pause(words.pausedBehind, PauseCause.BEHIND)
    }

    private fun pause(reason: String, cause: PauseCause) {
        if (phaseNow == VoicePhase.Ended) return
        // Paused already: only a pause for another app in front gives way, to one that says more (a call, the
        // background), so coming back to the front doesn't go on where a tap was needed.
        if (phaseNow is VoicePhase.Paused) {
            if (pausedFor == PauseCause.BEHIND) {
                pausedFor = cause
                _phase.value = VoicePhase.Paused(reason)
            }
            return
        }
        val wasSaying = speaking?.takeIf { it.kind == SpeechKind.REPLY }
        if (wasSaying != null) interrupted = wasSaying
        silence()
        // An approval prompt cut off is asked again from the start on resume.
        approvalId = null
        confirming = false
        pausedFor = cause
        _phase.value = VoicePhase.Paused(reason)
    }

    private fun resume() {
        // Still behind another app (a call ended meanwhile, or a tap before Android says Locus is in front): wait for it.
        if (!front) {
            pausedFor = PauseCause.BEHIND
            _phase.value = VoicePhase.Paused(words.pausedBehind)
            return
        }
        pausedFor = null
        _phase.value = VoicePhase.Idle(words.tapToTalk)
        lastHeardAt = now()
        val again = interrupted
        interrupted = null
        when {
            // The reply first, as it would be without the tap; then the tap is honoured (the user can tap to cut it short).
            again != null && approvalId == null -> speak(again.text, again.kind) { if (tappedBehind) listen(ListenFor.MESSAGE) else next() }
            tappedBehind -> listen(ListenFor.MESSAGE)
            else -> next()
        }
    }

    /** Stops the microphone and the voice, and forgets what was coming next. */
    private fun silence() {
        ears.cancel()
        bargeListening = false
        if (speaking != null) mouth.stop()
        speaking = null
        afterSpeech = {}
        _level.value = 0f
    }

    // ---------------------------------------------------------------- the user

    /** A tap on the big circle: talk now, interrupt, finish talking, or go on after a pause or error. */
    fun tap() {
        when (val p = phaseNow) {
            is VoicePhase.Speaking -> {
                // Barge-in by tap: stop talking and listen. An approval prompt keeps its question.
                val purpose = purposeAfter(p)
                silence()
                listen(purpose)
            }
            is VoicePhase.Listening -> ears.stop()
            is VoicePhase.Working, is VoicePhase.Idle -> {
                lastHeardAt = now()
                // Tapped before Android says Locus is in front: [listen] pauses, and the tap listens once it is.
                if (!front) tappedBehind = true
                listen(ListenFor.MESSAGE)
            }
            is VoicePhase.Failed -> {
                busyRetried = false
                lastHeardAt = now()
                next()
            }
            is VoicePhase.Paused -> {
                // Behind another app the pause goes on: the tap listens once Locus is in front.
                if (!front) tappedBehind = true
                resume()
            }
            is VoicePhase.TapApproval, VoicePhase.Ended -> Unit
        }
    }

    // ---------------------------------------------------------------- the agent

    fun onAgent(v: VoiceAgentView) {
        val previous = view
        view = v
        if (!started || phaseNow == VoicePhase.Ended) return
        // A task that started some other way (a tap in the chat): say its reply too.
        if (v.running && !previous.running && !awaitingReply) {
            awaitingReply = true
            baseline = previous.replyKey
        }
        if (v.running) sawRun = true
        if (!v.running && previous.running) runEndedAt = now()
        if (phaseNow is VoicePhase.Paused) return

        // The approval being handled was answered on screen (or went away): drop its prompt.
        if (approvalId != null && v.approval?.key != approvalId) {
            approvalId = null
            confirming = false
            if (inApproval()) {
                silence()
                next()
                return
            }
        }
        // A new approval interrupts status and an idle microphone, not someone mid-sentence.
        if (v.approval != null && approvalId == null && interruptible()) {
            silence()
            next()
            return
        }
        if (v.questionId != null && v.questionId != questionId && interruptible()) {
            silence()
            next()
            return
        }
        when (val p = phaseNow) {
            is VoicePhase.Working -> {
                if (!v.running) next() else {
                    val status = statusText(v)
                    if (!maybeSayStatus(v)) _phase.value = p.copy(status = status)
                }
            }
            is VoicePhase.Idle -> if (v.running || awaitingReply) next()
            else -> Unit
        }
    }

    /** About once a second: lets a finished run whose reply never showed move on. */
    fun tick() {
        if (!awaitingReply || view.running || phaseNow !is VoicePhase.Working) return
        if (!sawRun) {
            // Sent, but no run started: something on the chat screen is waiting for the user.
            if (now() - sentAt >= START_WAIT_MS) needsScreen(words.didNotStart)
            return
        }
        val ended = runEndedAt ?: return
        if (now() - ended >= REPLY_WAIT_MS) {
            awaitingReply = false
            runEndedAt = null
            speak(words.noReply, SpeechKind.NOTICE) { afterReply() }
        }
    }

    /**
     * Something only the chat screen can settle (the model can't take the message, the phone is hot):
     * voice mode stops listening and says so. [reason] is the chat's own wording.
     */
    fun needsScreen(reason: String) {
        if (phaseNow == VoicePhase.Ended) return
        silence()
        awaitingReply = false
        _phase.value = VoicePhase.Failed(words.fill(words.needsScreen, reason), VoiceFix.CHAT)
    }

    // ---------------------------------------------------------------- the recognizer

    fun heardLevel(level: Float) {
        if (phaseNow is VoicePhase.Listening) _level.value = level.coerceIn(0f, 1f)
    }

    fun heardPartial(text: String) {
        val p = phaseNow
        if (p is VoicePhase.Speaking && bargeListening) {
            if (!BargeIn.interrupts(text, p.text)) return
            // Barge-in by voice: stop talking; the recognition session that heard it goes on as the turn.
            val purpose = purposeAfter(p)
            bargeListening = false
            mouth.stop()
            speaking = null
            afterSpeech = {}
            _phase.value = VoicePhase.Listening(text, purpose)
            return
        }
        if (p is VoicePhase.Listening) _phase.value = p.copy(partial = text)
    }

    fun heard(text: String) {
        val p = phaseNow
        if (p is VoicePhase.Speaking && bargeListening) {
            bargeListening = false
            if (!BargeIn.interrupts(text, p.text)) {
                // Its own voice, or a word or two: keep talking, and keep an ear open.
                if (settings.interruptByVoice) listenDuringSpeech()
                return
            }
            val purpose = purposeAfter(p)
            mouth.stop()
            speaking = null
            afterSpeech = {}
            _phase.value = VoicePhase.Listening(text, purpose)
            handle(text, purpose)
            return
        }
        if (p !is VoicePhase.Listening) return
        _level.value = 0f
        if (text.isBlank()) return noSpeech(p.purpose)
        handle(text.trim(), p.purpose)
    }

    fun hearFailed(error: HearError) {
        val p = phaseNow
        if (p is VoicePhase.Speaking && bargeListening) {
            bargeListening = false
            // The barge-in ear timed out or failed: open it again while still talking, unless it can't work.
            if (settings.interruptByVoice && (error == HearError.NoSpeech || error == HearError.Busy)) listenDuringSpeech()
            return
        }
        if (p !is VoicePhase.Listening) return
        _level.value = 0f
        when (error) {
            HearError.NoSpeech -> noSpeech(p.purpose)
            HearError.Busy -> if (!busyRetried) {
                busyRetried = true
                ears.cancel()
                ears.listen()
            } else {
                _phase.value = VoicePhase.Failed(words.recognizerBusy)
            }
            HearError.Permission -> _phase.value = VoicePhase.Failed(words.micNeeded, VoiceFix.MIC_PERMISSION)
            HearError.NothingHeard -> _phase.value = VoicePhase.Idle(words.nothingHeard)
            is HearError.Failed -> _phase.value = VoicePhase.Failed(error.message, error.fix)
        }
    }

    private fun noSpeech(purpose: ListenFor) {
        when {
            purpose != ListenFor.MESSAGE -> unclearAnswer()
            // Listening was the user's own tap while the agent works: back to waiting quietly.
            view.running -> next()
            // Nothing said for a while: the microphone goes off and voice mode waits for a tap, saying
            // why, instead of closing under the person.
            now() - lastHeardAt >= SILENCE_END_MS -> {
                silence()
                _phase.value = VoicePhase.Idle(words.nothingHeard)
            }
            else -> listen(ListenFor.MESSAGE)
        }
    }

    private fun handle(text: String, purpose: ListenFor) {
        lastHeardAt = now()
        busyRetried = false
        when (purpose) {
            ListenFor.MESSAGE -> message(text)
            ListenFor.APPROVAL, ListenFor.CONFIRM -> approvalAnswer(text, purpose == ListenFor.CONFIRM)
        }
    }

    private fun message(text: String) {
        val v = view
        when {
            // Words spoken while an open question waits answer it (the composer's rule).
            v.questionId != null -> {
                agent.send(text)
                awaitingReply = true
                sawRun = v.running
                sentAt = now()
                _phase.value = VoicePhase.Working(words.answering)
            }
            v.running -> {
                // A mid-task note: read at the agent's next step, without stopping it.
                agent.send(text)
                speak(words.noteAck, SpeechKind.NOTICE) { next() }
            }
            else -> {
                baseline = v.replyKey
                awaitingReply = true
                sawRun = false
                sentAt = now()
                runEndedAt = null
                statusLabel = null
                statusAt = 0L
                agent.send(text)
                _phase.value = VoicePhase.Working(words.sending)
            }
        }
    }

    // ---------------------------------------------------------------- approvals

    private fun approvalAnswer(text: String, confirmStep: Boolean) {
        val request = view.approval?.takeIf { it.key == approvalId }
        // Answered on screen meanwhile, or no longer one voice may answer.
        if (request == null || !VoiceApprovals.voiceAllowed(request, words)) return next()
        when (VoiceApprovals.parse(text, confirmStep, words.answers)) {
            VoiceReply.DENY -> {
                agent.answer(request.key, false)
                approvalId = null
                confirming = false
                speak(words.denied, SpeechKind.NOTICE) { next() }
            }
            VoiceReply.ALLOW -> if (!confirmStep) {
                confirming = true
                unclear = 0
                speak(words.confirmPrompt, SpeechKind.PROMPT) { listen(ListenFor.CONFIRM) }
            } else unclearAnswer()
            VoiceReply.CONFIRM -> if (confirmStep) {
                agent.answer(request.key, true)
                approvalId = null
                confirming = false
                speak(words.allowed, SpeechKind.NOTICE) { next() }
            } else unclearAnswer()
            VoiceReply.UNCLEAR -> unclearAnswer()
        }
    }

    private fun unclearAnswer() {
        val request = view.approval?.takeIf { it.key == approvalId } ?: return next()
        unclear++
        if (unclear >= MAX_UNCLEAR) {
            confirming = false
            speak(words.unclearTap, SpeechKind.PROMPT) { _phase.value = VoicePhase.TapApproval(request, words.notClear) }
            return
        }
        val step = if (confirming) ListenFor.CONFIRM else ListenFor.APPROVAL
        speak(if (confirming) words.unclearConfirm else words.unclearAgain, SpeechKind.PROMPT) { listen(step) }
    }

    private fun startApproval(request: ApprovalRequest) {
        approvalId = request.key
        confirming = false
        unclear = 0
        val reason = VoiceApprovals.tapReason(request, words)
        if (reason != null) {
            speak(VoiceApprovals.tapPrompt(request, reason, words), SpeechKind.PROMPT) { _phase.value = VoicePhase.TapApproval(request, reason) }
        } else {
            speak(VoiceApprovals.askPrompt(request, words), SpeechKind.PROMPT) { listen(ListenFor.APPROVAL) }
        }
    }

    // ---------------------------------------------------------------- what next

    /** Decides what to do when nothing is in progress. */
    private fun next() {
        if (phaseNow == VoicePhase.Ended || phaseNow is VoicePhase.Paused) return
        val v = view
        val approval = v.approval
        if (approval != null) {
            if (approvalId != approval.key) return startApproval(approval)
            // Already handled: a tap-only request waits for the tap.
            VoiceApprovals.tapReason(approval, words)?.let { _phase.value = VoicePhase.TapApproval(approval, it) } ?: run {
                if (phaseNow !is VoicePhase.TapApproval) listen(if (confirming) ListenFor.CONFIRM else ListenFor.APPROVAL)
            }
            return
        }
        if (v.questionId != null && v.questionId != questionId) {
            questionId = v.questionId
            return speak(v.question.orEmpty(), SpeechKind.PROMPT) { listen(ListenFor.MESSAGE) }
        }
        if (awaitingReply && !v.running && !sawRun) {
            // Sent; the run hasn't shown up yet.
            _phase.value = VoicePhase.Working(words.sending)
            return
        }
        if (awaitingReply && !v.running) {
            val reply = v.replyText
            if (v.replyKey != null && v.replyKey != baseline && reply != null) {
                awaitingReply = false
                runEndedAt = null
                return speak(SpeechText.forVoice(reply, speech = speechWords), SpeechKind.REPLY) { afterReply() }
            }
            if (v.error != null) {
                awaitingReply = false
                runEndedAt = null
                return speak(words.fill(words.wentWrong, SpeechText.prepare(v.error, speechWords)), SpeechKind.NOTICE) { afterReply() }
            }
            // The run ended and its reply isn't in the chat yet: wait a moment ([tick]).
            if (runEndedAt == null) runEndedAt = now()
            _phase.value = VoicePhase.Working(words.finishing)
            return
        }
        if (v.running) {
            _phase.value = VoicePhase.Working(statusText(v))
            maybeSayStatus(v)
            return
        }
        if (settings.autoListen) listen(ListenFor.MESSAGE) else _phase.value = VoicePhase.Idle(words.tapToTalk)
    }

    private fun afterReply() {
        lastHeardAt = now()
        next()
    }

    private fun listen(purpose: ListenFor) {
        if (phaseNow == VoicePhase.Ended || phaseNow is VoicePhase.Paused) return
        if (!front) return pause(words.pausedBehind, PauseCause.BEHIND)
        tappedBehind = false
        _phase.value = VoicePhase.Listening("", purpose)
        _level.value = 0f
        listenStartedAt = now()
        ears.listen()
    }

    private fun speak(text: String, kind: SpeechKind, then: () -> Unit) {
        if (!front) return pauseBeforeSpeaking(text, kind)
        val id = ++speechId
        val phase = VoicePhase.Speaking(text, kind)
        speaking = phase
        afterSpeech = then
        _phase.value = phase
        mouth.speak(text, id)
        // Short notices aren't worth an open microphone.
        if (settings.interruptByVoice && kind != SpeechKind.NOTICE) listenDuringSpeech()
    }

    private fun listenDuringSpeech() {
        if (!front) return
        bargeListening = true
        listenStartedAt = now()
        ears.listen()
    }

    /** The voice finished saying utterance [id]. */
    fun spoken(id: Int) {
        if (id != speechId || speaking == null) return
        speaking = null
        if (bargeListening) {
            bargeListening = false
            ears.cancel()
        }
        val then = afterSpeech
        afterSpeech = {}
        then()
    }

    /** The voice couldn't say utterance [id]. */
    fun speakFailed(id: Int, message: String) {
        if (id != speechId || speaking == null) return
        silence()
        _phase.value = VoicePhase.Failed(message)
    }

    // ---------------------------------------------------------------- helpers

    private fun purposeAfter(p: VoicePhase.Speaking): ListenFor =
        if (p.kind == SpeechKind.PROMPT && approvalId != null) (if (confirming) ListenFor.CONFIRM else ListenFor.APPROVAL) else ListenFor.MESSAGE

    private fun inApproval(): Boolean = when (val p = phaseNow) {
        is VoicePhase.TapApproval -> true
        is VoicePhase.Listening -> p.purpose != ListenFor.MESSAGE
        is VoicePhase.Speaking -> p.kind == SpeechKind.PROMPT
        else -> false
    }

    /** Status, waiting, or a microphone nobody has spoken into yet. */
    private fun interruptible(): Boolean = when (val p = phaseNow) {
        is VoicePhase.Working, is VoicePhase.Idle -> true
        is VoicePhase.Speaking -> p.kind == SpeechKind.STATUS || p.kind == SpeechKind.NOTICE
        is VoicePhase.Listening -> p.partial.isBlank() && p.purpose == ListenFor.MESSAGE
        else -> false
    }

    private fun statusText(v: VoiceAgentView): String = v.activeTool?.let(words.activity) ?: words.thinking

    /** Says what the agent is doing, when spoken status is on and it changed, no more often than every [STATUS_GAP_MS]. */
    private fun maybeSayStatus(v: VoiceAgentView): Boolean {
        if (!settings.spokenStatus || phaseNow !is VoicePhase.Working) return false
        val tool = v.activeTool ?: return false
        val label = words.activity(tool)
        val t = now()
        if (label == statusLabel || (statusLabel != null && t - statusAt < STATUS_GAP_MS)) return false
        val first = statusLabel == null
        statusLabel = label
        statusAt = t
        speak(words.fill(if (first) words.firstStatus else words.status, label), SpeechKind.STATUS) { next() }
        return true
    }

    /** Markdown as speech, with "Code block." and the like in the same language. */
    private val speechWords = words.speech

    companion object {
        /** Listening with nothing heard for this long (after the last words or reply) turns the microphone off until a tap. */
        const val SILENCE_END_MS = 30_000L

        /** A spoken status at most this often. */
        const val STATUS_GAP_MS = 15_000L

        /** How long to wait for a finished run's reply to reach the chat. */
        const val REPLY_WAIT_MS = 4_000L

        /** How long to wait for a sent message's run to start before pointing at the chat screen. */
        const val START_WAIT_MS = 10_000L

        /** Unclear answers to an approval before handing it to the screen. */
        const val MAX_UNCLEAR = 2

        /** A transient focus loss this soon after starting to listen is the recognizer's own. */
        const val RECOGNIZER_FOCUS_MS = 2_000L
    }
}

/**
 * Barge-in by voice: whether what the recognizer heard while Locus talks is the user, not Locus's own
 * voice coming back through the microphone. It must hold at least [MIN_WORDS] words that aren't in
 * what's being said (Pipecat's MinWords strategy, plus an echo check). So "allow" can never be picked
 * up from the approval prompt that says "allow" itself.
 */
internal object BargeIn {
    const val MIN_WORDS = 2

    fun interrupts(heard: String, saying: String): Boolean {
        val said = words(saying).toSet()
        return words(heard).count { it !in said } >= MIN_WORDS
    }

    private fun words(text: String): List<String> = text.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotEmpty() }
}

/** SpeechRecognizer's error codes (android.speech.SpeechRecognizer.ERROR_*), as [HearError]s. */
internal fun hearError(code: Int, words: VoiceWords = VoiceWords()): HearError = when (code) {
    6, 7 -> HearError.NoSpeech // ERROR_SPEECH_TIMEOUT, ERROR_NO_MATCH
    8 -> HearError.Busy // ERROR_RECOGNIZER_BUSY
    9 -> HearError.Permission // ERROR_INSUFFICIENT_PERMISSIONS
    5 -> HearError.NothingHeard // ERROR_CLIENT
    1, 2 -> HearError.Failed(words.needsConnection) // NETWORK_TIMEOUT, NETWORK
    4, 10 -> HearError.Failed(words.serviceBusy) // SERVER, TOO_MANY_REQUESTS
    12, 13 -> HearError.Failed(words.noLanguage, VoiceFix.SPEECH_SETTINGS) // LANGUAGE_NOT_SUPPORTED, LANGUAGE_UNAVAILABLE
    3 -> HearError.Failed(words.noMicrophone) // ERROR_AUDIO
    11 -> HearError.Failed(words.recognizerClosed) // ERROR_SERVER_DISCONNECTED
    else -> HearError.Failed(words.listeningStopped)
}
