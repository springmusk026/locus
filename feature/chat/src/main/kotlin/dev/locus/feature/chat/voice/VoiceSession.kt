package dev.locus.feature.chat.voice

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.SpeechText
import kotlinx.coroutines.flow.StateFlow

/** The speech recognizer, as voice mode uses it. Results come back through [EarsListener]. */
internal interface VoiceEars {
    /** Starts one recognition session (it ends by itself after the speaker pauses). */
    fun listen()

    /**
     * As [listen]; [patient] asks the recognizer to sit through pauses and to give what it heard in parts
     * ([EarsListener.heardSegment]). Only a hint: many recognizers ignore it, so [VoiceTurn] doesn't depend on it.
     */
    fun listen(patient: Boolean) = listen()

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

    /**
     * Refuses a coding agent's permission request [key] ([VoiceGate]): its "reject once", else it is cancelled. True when
     * a request was waiting and was refused; false when it no longer waited (answered on its card meanwhile).
     */
    fun deny(key: String): Boolean = false

    /**
     * Fills what was said into question [key]'s card ([VoiceGate.fillable]) without sending it; returns what was
     * filled in, as said back ("PostgreSQL"), or null when it doesn't fit the question.
     */
    fun fill(key: String, text: String): String? = null

    /** Stops the coding agent's turn (a stop word). */
    fun stop() = Unit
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

    /** Install or set up a text-to-speech engine in Android's settings. */
    TTS_SETTINGS,

    /** Something on the chat screen needs an answer first: go back to it. */
    CHAT,

    /** The coding agent's program ended or its connection dropped: start it again, in place. */
    RECONNECT,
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
    /** What the agent is doing, ready to show and say; wins over [activeTool]. */
    val activity: String? = null,
    /** The coding agent's turn running (when it started); null in a Locus chat. A new one while running: the queue went on. */
    val turn: Long? = null,
    /**
     * While a coding agent's [turn] runs: the reply before that turn's own message (null: none), so the answer being
     * written now is the one awaited, also when voice mode opens mid-turn. Unused in a Locus chat.
     */
    val turnBaseline: String? = null,
    /** How the last turn ended when it wasn't with a reply (stopped, refused, a limit, an error): said instead of the reply. */
    val ending: String? = null,
    /** A coding agent's permission request or question: never allowed or answered by voice ([VoiceGate]). */
    val gate: VoiceGate? = null,
    /** The agent can't take a message now (not signed in, its program ended): voice mode stops with why. */
    val blocked: VoiceBlock? = null,
    /** The chat's latest timer or alarm handed to Clock (its step's key): Clock may have covered Locus ([VoiceClock]). */
    val clockAsked: String? = null,
)

/** Why voice mode paused: what may resume it without a tap. */
internal enum class PauseCause {
    /** A call or another app's short sound: back when audio focus is. */
    FOCUS_TRANSIENT,

    /** Another app's audio for good: a tap. */
    FOCUS,

    /** Locus left the screen: a tap. */
    BACKGROUND,

    /** Another app is in front, Locus still on screen: back when Locus is in front. */
    BEHIND,

    /** Nothing more was said for long, or one message went on for very long ([VoiceTurn]): a tap. */
    SILENCE,
}

/** What voice mode is listening for. */
internal enum class ListenFor {
    MESSAGE,
    APPROVAL,
    CONFIRM,

    /** Once, after a coding agent's permission prompt: only a no counts ([VoiceAgent.deny]). */
    DENY,

    /** Once, after a question that takes a short answer: filled into its card, never sent ([VoiceAgent.fill]). */
    FILL,

    /** One short session after a spoken status: only a stop word counts. */
    STOP,
}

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

    /** A coding agent's permission or question ([VoiceGate]) waits for a touch on its card; the microphone is off. */
    data class TapScreen(val reason: String) : VoicePhase

    /** [said]: what was heard and not sent yet; it is kept, and listening again goes on from it. */
    data class Paused(val reason: String, val said: String = "") : VoicePhase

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
    /** How often it speaks while the agent works, and stop words: a Locus chat's by default ([VoiceRules.AGENT]). */
    private val rules: VoiceRules = VoiceRules(),
) : EarsListener {
    /** The voice, the microphone and the phase they show. */
    private val io = VoiceDevices(ears, mouth, now, { settings }, words) { text, kind -> pauseBeforeSpeaking(text, kind) }
    val phase: StateFlow<VoicePhase> = io.phase

    /** The microphone's level, 0–1, while listening; 0 otherwise. */
    val level: StateFlow<Float> = io.level

    private var view = VoiceAgentView()

    /** A coding agent's permission requests and questions. */
    private val gates = VoiceGateFlow(io, agent, words, { view }, { next() }) { listen(it) }
    private var started = false

    /** The message being said now, joined across pauses. */
    private val turn = VoiceTurn(io, ears, now, { settings }, ::sendTurn, { noSpeech(ListenFor.MESSAGE) }) {
        pause(words.pausedSilence, PauseCause.SILENCE)
    }

    // The turn voice mode is waiting on: speak the first reply after [baseline].
    private var awaitingReply = false
    private var baseline: String? = null
    private var runEndedAt: Long? = null

    // Whether the run for what was sent has been seen (so an earlier run's error isn't read as this one's).
    private var sawRun = false
    private var sentAt = 0L

    private val approvals = VoiceApprovalFlow(io, agent, words, { view }, { next() }) { listen(it) }

    private var questionId: String? = null

    // The reply of a turn that ended while a coding agent's queue went straight on.
    private var owed: String? = null

    /** The failure shown for [VoiceAgentView.blocked]: it goes on by itself when the block clears. */
    private var blockShown: VoicePhase.Failed? = null

    // Spoken status, at most every [VoiceRules.statusGapMs], and only when it changes.
    private val status = VoiceStatus(rules, words)

    private val phaseNow: VoicePhase get() = io.phaseState.value

    private var busyRetried = false
    private var lastHeardAt = 0L

    /** Why the session is paused, while it is: which event may resume it by itself. */
    private var pausedFor: PauseCause? = null

    private val clock = VoiceClock(now)

    private val away = VoiceAway(now)

    /** A reply interrupted by a pause, said again on resume. */
    private var interrupted: VoicePhase.Speaking? = null

    /** What's heard now cut a reply short (barge-in): a stop word then only ends the reading. */
    private var bargedOverReply = false

    /** What was said and isn't sent yet. */
    val unsent: String get() = turn.unsent

    // ---------------------------------------------------------------- lifecycle

    /** [unsent]: what was said and not sent when the screen was recreated (a rotation). */
    fun start(unsent: String = "") {
        if (started) return
        started = true
        turn.keep(unsent)
        lastHeardAt = now()
        // A task already running when voice mode opens: say its reply when it ends.
        if (view.running) {
            awaitingReply = true
            sawRun = true
            baseline = baselineOf(view)
        }
        // Opened (or recreated) while another app is in front: the microphone waits for Locus to be in front.
        if (io.front) goOn() else pause(words.pausedBehind, PauseCause.BEHIND)
    }

    /** The Stop button, or leaving the screen. The agent's task goes on in the chat. */
    fun end() {
        if (phaseNow == VoicePhase.Ended) return
        turn.keep("")
        io.silence()
        io.phaseState.value = VoicePhase.Ended
    }

    /** Audio focus lost: a call, or another app's audio. [transient]: it comes back by itself. */
    fun focusLost(transient: Boolean) {
        // A speech recognizer may take audio focus itself as it starts listening: that is our own
        // microphone, not a call. A loss later than that is someone else's.
        val ours = phaseNow is VoicePhase.Listening || io.bargeListening
        if (transient && ours && now() - io.listenStartedAt < RECOGNIZER_FOCUS_MS) return
        pauseForFocus(transient)
    }

    /**
     * Another app holds audio focus as voice mode opens (a call), and Android gives it back when that ends: a pause
     * however new the microphone is, since a recognizer's own focus never delays ours.
     */
    fun focusDelayed() = pauseForFocus(transient = true)

    private fun pauseForFocus(transient: Boolean) =
        pause(if (transient) words.pausedTransient else words.pausedFocus, if (transient) PauseCause.FOCUS_TRANSIENT else PauseCause.FOCUS)

    fun focusGained() {
        if (phaseNow is VoicePhase.Paused && pausedFor == PauseCause.FOCUS_TRANSIENT) resume()
    }

    /** Locus left the screen: no listening in the background. Behind a Clock that Locus itself asked, it's a pause like any other app's. */
    fun backgrounded() = if (clock.covers) pause(words.pausedBehind, PauseCause.BEHIND) else pause(words.pausedBackground, PauseCause.BACKGROUND)

    /** The request to Clock is only read now, after the pause it caused: that pause ends by itself after all. */
    private fun clockExplainsPause(asked: Boolean): Boolean {
        val explains = asked && phaseNow is VoicePhase.Paused && pausedFor == PauseCause.BACKGROUND && clock.explains(io.front)
        // Not in front yet, this only names the pause for what it is.
        if (explains) resume()
        return explains
    }

    /**
     * Whether Locus is the app in front: the top resumed activity (docs/design/adaptive-ready-tier3.md). In split
     * screen or a desktop window another app can be in front while Locus stays on screen and resumed; then the
     * microphone and the voice stop, and both go on by themselves once Locus is in front again.
     */
    fun inFront(inFront: Boolean) {
        if (inFront && !io.front) clock.back()
        io.front = inFront
        if (!started) return
        // Waiting for a tap, the microphone and the voice are off already: that wait stays as it is, and [listen] and
        // [speak] pause instead while another app is in front (an agent update can't turn the microphone on).
        when {
            !inFront -> if (!waitingForTap()) pause(words.pausedBehind, PauseCause.BEHIND)
            phaseNow !is VoicePhase.Paused || pausedFor != PauseCause.BEHIND -> away.back()
            away.tooLong && !io.tappedBehind -> waitForTap()
            else -> resume()
        }
    }

    /** Locus was left during a call and opened again long after it ended: that needs a tap, as any other leaving does. */
    private fun waitForTap() {
        pausedFor = PauseCause.BACKGROUND
        io.phaseState.value = VoicePhase.Paused(words.pausedBackground, turn.kept)
    }

    /** Idle, a failure or an approval only a tap answers: nothing listens or speaks until the person acts. */
    private fun waitingForTap(): Boolean = when (phaseNow) {
        is VoicePhase.Idle, is VoicePhase.Failed, is VoicePhase.TapApproval, is VoicePhase.TapScreen -> true
        else -> false
    }

    /**
     * Something was about to be said while another app is in front: pause instead, so it's said when Locus is in
     * front again. A reply or a notice is kept and said then; an approval or a question is asked again from the start.
     */
    private fun pauseBeforeSpeaking(text: String, kind: SpeechKind) {
        when {
            kind == SpeechKind.REPLY || kind == SpeechKind.NOTICE -> interrupted = VoicePhase.Speaking(text, kind)
            kind == SpeechKind.PROMPT && approvals.key == null -> questionId = null
            else -> Unit
        }
        pause(words.pausedBehind, PauseCause.BEHIND)
    }

    private fun pause(reason: String, cause: PauseCause) {
        if (phaseNow == VoicePhase.Ended) return
        // Paused already: only a pause for another app in front gives way, to one that says more (a call, the
        // background), so coming back to the front doesn't go on where a tap was needed. Leaving during a call: [away].
        if (phaseNow is VoicePhase.Paused) {
            if (cause == PauseCause.BACKGROUND && pausedFor == PauseCause.FOCUS_TRANSIENT) away.left()
            if (pausedFor == PauseCause.BEHIND) {
                pausedFor = cause
                io.phaseState.value = VoicePhase.Paused(reason, turn.kept)
            }
            return
        }
        // Someone was mid-sentence: the words stay, and listening goes on from them.
        val answering = listeningForMessage
        turn.keep()
        val saying = io.speaking
        if (saying?.kind == SpeechKind.REPLY) interrupted = saying
        // An open question cut off, or not answered yet, is asked again: nothing else would open the microphone for it.
        val question = saying?.kind == SpeechKind.PROMPT && approvals.key == null && gates.key == null
        if (question || (answering && turn.kept.isEmpty())) questionId = null
        io.silence()
        // An approval prompt (or a coding agent's gate) cut off is asked again from the start on resume.
        approvals.drop()
        gates.key = null
        away.reset()
        pausedFor = cause
        io.phaseState.value = VoicePhase.Paused(reason, turn.kept)
    }

    private fun resume() {
        // Still behind another app (a call ended meanwhile, or a tap before Android says Locus is in front): wait for it.
        if (!io.front) {
            away.callEnded()
            pausedFor = PauseCause.BEHIND
            io.phaseState.value = VoicePhase.Paused(words.pausedBehind, turn.kept)
            return
        }
        pausedFor = null
        io.phaseState.value = VoicePhase.Idle(words.tapToTalk)
        lastHeardAt = now()
        val again = interrupted
        interrupted = null
        when {
            // The reply first, as it would be without the tap; then the tap is honoured (the user can tap to cut it short).
            again != null && approvals.key == null -> io.speak(again.text, again.kind) { if (io.tappedBehind) listen(ListenFor.MESSAGE) else next() }
            io.tappedBehind -> listen(ListenFor.MESSAGE)
            else -> goOn()
        }
    }

    /** After a pause or a failure: on with the half-said message, unless something on the screen asks first. */
    private fun goOn() {
        val asked = view.approval != null || view.gate != null || (view.questionId != null && view.questionId != questionId)
        if (turn.kept.isNotEmpty() && !asked) listen(ListenFor.MESSAGE) else next()
    }

    // ---------------------------------------------------------------- the user

    /** A tap on the big circle: talk now, interrupt, finish talking, or go on after a pause or error. */
    fun tap() {
        turn.holding = false
        when (val p = phaseNow) {
            is VoicePhase.Speaking -> {
                // Barge-in by tap: stop talking and listen. An approval prompt keeps its question; a gate's may go to its card.
                val purpose = purposeAfter(p)
                io.silence()
                if (purpose == ListenFor.DENY && view.gate?.takeIf { it.key == gates.key }?.let(::gatePurpose) == null) gates.tapScreen() else listen(purpose)
            }
            is VoicePhase.Listening -> if (p.purpose == ListenFor.MESSAGE) turn.finish() else ears.stop()
            is VoicePhase.Working, is VoicePhase.Idle -> {
                lastHeardAt = now()
                // Tapped before Android says Locus is in front: [listen] pauses, and the tap listens once it is.
                if (!io.front) io.tappedBehind = true
                listen(ListenFor.MESSAGE)
            }
            is VoicePhase.Failed -> {
                busyRetried = false
                lastHeardAt = now()
                goOn()
            }
            is VoicePhase.Paused -> {
                // Behind another app the pause goes on: the tap listens once Locus is in front.
                if (!io.front) io.tappedBehind = true
                resume()
            }
            // A gate's card: listen again for a no, or for the answer to fill in; a form voice can't fill waits for the card.
            is VoicePhase.TapScreen -> view.gate?.takeIf { it.key == gates.key }?.let(::gatePurpose)?.let {
                lastHeardAt = now()
                listen(it)
            }
            is VoicePhase.TapApproval, VoicePhase.Ended -> Unit
        }
    }

    /** The circle is held: it listens as by a tap, and nothing is sent until [release], however long the pauses. */
    fun hold() {
        if (phaseNow !is VoicePhase.Listening) tap()
        turn.holding = listeningForMessage
    }

    /** The circle was let go: what was said goes now. */
    fun release() {
        if (turn.holding && listeningForMessage) turn.finish()
        turn.holding = false
    }

    private val listeningForMessage: Boolean get() = (phaseNow as? VoicePhase.Listening)?.purpose == ListenFor.MESSAGE

    // ---------------------------------------------------------------- the agent

    fun onAgent(v: VoiceAgentView) {
        val previous = view
        view = v
        val clockAsked = clock.asked(v.clockAsked, started)
        if (!started || phaseNow == VoicePhase.Ended) return
        // A task that started some other way (a tap in the chat): say its reply too.
        if (v.running && !previous.running && !awaitingReply) {
            awaitingReply = true
            baseline = baselineOf(v, previous.replyKey)
        }
        noteTurnOver(previous, v)
        // A message that waited out the block (a sign-in) goes now: its reply is awaited again, also when paused.
        if (previous.blocked != null && v.blocked == null && v.running) {
            awaitingReply = true
            baseline = baselineOf(v)
        }
        if (v.running) sawRun = true
        if (!v.running && previous.running) runEndedAt = now()
        if (clockExplainsPause(clockAsked) || phaseNow is VoicePhase.Paused) return
        if (blockChanged(previous, v) || gates.changed(v) || sayOwedNow()) return

        // The approval being handled was answered on screen (or went away): drop its prompt.
        if (approvals.key != null && v.approval?.key != approvals.key) {
            approvals.drop()
            if (phaseNow.inApproval) {
                io.silence()
                next()
                return
            }
        }
        // A new approval interrupts status and an idle microphone, not someone mid-sentence.
        if (v.approval != null && approvals.key == null && phaseNow.interruptible) {
            io.silence()
            next()
            return
        }
        if (v.questionId != null && v.questionId != questionId && phaseNow.interruptible) {
            io.silence()
            next()
            return
        }
        when (val p = phaseNow) {
            is VoicePhase.Working -> {
                if (!v.running) next() else {
                    val status = statusText(v)
                    if (!maybeSayStatus(v)) io.phaseState.value = p.copy(status = status)
                }
            }
            is VoicePhase.Idle -> if (v.running || awaitingReply) next()
            else -> Unit
        }
    }

    /** Every [TICK_MS]: ends a message after its pause, and lets a finished run whose reply never showed move on. */
    fun tick() {
        if (listeningForMessage) turn.tick()
        io.tick()
        // A coding agent's long turn: a status that waited for its gap, or "Still working".
        if (rules.stillWorkingMs != null && view.running && phaseNow is VoicePhase.Working) maybeSayStatus(view)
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
            io.speak(words.noReply, SpeechKind.NOTICE) { afterReply() }
        }
    }

    /**
     * Something only the chat screen can settle (the model can't take the message, the phone is hot):
     * voice mode stops listening and says so. [reason] is the chat's own wording.
     */
    fun needsScreen(reason: String) {
        if (phaseNow == VoicePhase.Ended) return
        turn.keep()
        io.silence()
        awaitingReply = false
        io.phaseState.value = VoicePhase.Failed(words.fill(words.needsScreen, reason), VoiceFix.CHAT)
    }

    // ---------------------------------------------------------------- the recognizer

    override fun heardPartial(text: String) {
        val p = phaseNow
        when {
            p is VoicePhase.Speaking && io.bargeListening -> if (BargeIn.heardOver(text, p, rules.stopWords, words)) bargeIn(p, text)
            p !is VoicePhase.Listening -> Unit
            p.purpose == ListenFor.MESSAGE -> turn.partial(text)
            else -> io.phaseState.value = p.copy(partial = text)
        }
    }

    /** Barge-in by voice: stop talking; the recognition session that heard [text] goes on as the turn. */
    private fun bargeIn(p: VoicePhase.Speaking, text: String): ListenFor {
        val purpose = purposeAfter(p)
        bargedOverReply = p.kind == SpeechKind.REPLY
        io.bargeListening = false
        mouth.stop()
        io.speaking = null
        io.afterSpeech = {}
        io.phaseState.value = VoicePhase.Listening(text, purpose)
        if (purpose == ListenFor.MESSAGE) {
            turn.keep(turn.kept)
            turn.partial(text)
        }
        return purpose
    }

    /** The recognizer noticed someone starting to talk; the words come later, or never (a noise). */
    override fun heardSpeech() {
        if (listeningForMessage) turn.mic.speech()
    }

    /** A part of what is being said, from a recognizer that goes on listening after it ([VoiceEars.listen] patient). */
    override fun heardSegment(text: String) {
        if (!listeningForMessage) return
        if (!turn.hadWords && stopsNow(text)) {
            io.silence()
            sendTurn(text.trim())
        } else {
            turn.segment(text)
        }
    }

    /** A patient recognition session ended; its words came as [heardSegment]s. */
    override fun heardEnd() {
        if (listeningForMessage) turn.result("")
    }

    override fun heard(text: String) {
        val p = phaseNow
        if (p is VoicePhase.Speaking && io.bargeListening) {
            io.bargeListening = false
            io.bargeAnswered()
            if (!BargeIn.heardOver(text, p, rules.stopWords, words)) {
                // Its own voice, or a word or two: keep talking, and keep an ear open.
                if (settings.interruptByVoice) io.listenDuringSpeech()
                return
            }
            val purpose = bargeIn(p, text)
            return if (purpose == ListenFor.MESSAGE) heardMessage(text) else handle(text, purpose)
        }
        if (p !is VoicePhase.Listening) return
        io.levelState.value = 0f
        if (p.purpose == ListenFor.MESSAGE) return heardMessage(text)
        if (text.isBlank()) return noSpeech(p.purpose)
        handle(text.trim(), p.purpose)
    }

    /** A stop word is acted on at once; anything else is the message being said, or a part of it ([VoiceTurn]). */
    private fun heardMessage(text: String) {
        if (!turn.hadWords && stopsNow(text)) sendTurn(text.trim()) else turn.result(text)
    }

    private fun sendTurn(text: String) {
        turn.keep("")
        handle(text, ListenFor.MESSAGE)
    }

    override fun hearFailed(error: HearError) {
        val p = phaseNow
        if (p is VoicePhase.Speaking && io.bargeListening) {
            io.bargeListening = false
            // The barge-in ear timed out: open it again while still talking. Busy: once more, in a moment. Else it can't work.
            when {
                !settings.interruptByVoice -> Unit
                error == HearError.NoSpeech -> {
                    io.bargeAnswered()
                    io.listenDuringSpeech()
                }
                error == HearError.Busy -> io.bargeBusy()
            }
            return
        }
        if (p !is VoicePhase.Listening) return
        io.levelState.value = 0f
        when {
            p.purpose == ListenFor.MESSAGE && turn.failed(error) -> Unit
            endsQuietly(error, p.purpose) -> noSpeech(p.purpose)
            else -> listenFailed(error, p.purpose)
        }
    }

    private fun listenFailed(error: HearError, purpose: ListenFor) {
        when (error) {
            HearError.NoSpeech -> noSpeech(purpose)
            HearError.Busy -> if (!busyRetried) {
                busyRetried = true
                ears.cancel()
                io.reopenMic(later = true)
            } else {
                io.phaseState.value = VoicePhase.Failed(words.recognizerBusy)
            }
            HearError.Permission -> io.phaseState.value = VoicePhase.Failed(words.micNeeded, VoiceFix.MIC_PERMISSION)
            HearError.NothingHeard -> io.phaseState.value = VoicePhase.Idle(words.nothingHeard)
            is HearError.Failed -> io.phaseState.value = VoicePhase.Failed(error.message, error.fix)
        }
    }

    private fun noSpeech(purpose: ListenFor) {
        when {
            // A stop word's session: the agent goes on working.
            purpose == ListenFor.STOP -> next()
            // Silence to a gate: its card waits for a tap.
            purpose == ListenFor.DENY || purpose == ListenFor.FILL -> gates.tapScreen()
            purpose != ListenFor.MESSAGE -> approvals.unclear()
            // Listening was the user's own tap while the agent works: back to waiting quietly.
            view.running && !turn.holding -> next()
            // Nothing said for a while: the microphone goes off and voice mode waits for a tap, saying
            // why, instead of closing under the person.
            now() - lastHeardAt >= SILENCE_END_MS -> {
                io.silence()
                io.phaseState.value = VoicePhase.Idle(words.nothingHeard)
            }
            else -> listen(ListenFor.MESSAGE)
        }
    }

    private fun handle(text: String, purpose: ListenFor) {
        lastHeardAt = now()
        busyRetried = false
        when (purpose) {
            ListenFor.MESSAGE -> message(text)
            ListenFor.APPROVAL, ListenFor.CONFIRM -> approvals.answer(text, purpose == ListenFor.CONFIRM)
            ListenFor.DENY -> gates.deny(text)
            ListenFor.FILL -> gates.fill(text)
            // After a status only a stop word counts; anything else (a television) is dropped.
            ListenFor.STOP -> if (words.isStop(text, polite = true) && view.running) gates.stopTurn() else next()
        }
    }

    private fun message(text: String) {
        val v = view
        val overReply = bargedOverReply
        bargedOverReply = false
        if (isStopWord(text, overReply)) return if (overReply) next() else gates.stopTurn()
        when {
            // Words spoken while an open question waits answer it (the composer's rule).
            v.questionId != null -> {
                agent.send(text)
                awaitingReply = true
                sawRun = v.running
                sentAt = now()
                io.phaseState.value = VoicePhase.Working(words.answering)
            }
            v.running -> {
                // A mid-task note: read at the agent's next step, without stopping it.
                agent.send(text)
                io.speak(words.noteAck, SpeechKind.NOTICE) { next() }
            }
            else -> {
                baseline = v.replyKey
                awaitingReply = true
                sawRun = false
                sentAt = now()
                runEndedAt = null
                status.reset()
                agent.send(text)
                io.phaseState.value = VoicePhase.Working(words.sending)
            }
        }
    }

    /**
     * A stop word said over a reply only ends the reading; while a turn runs (over its status, or after a tap) it stops
     * the turn. Said to an idle agent it is a message like any other ("Go on or stop here?" "Stop.").
     */
    private fun isStopWord(text: String, overReply: Boolean): Boolean =
        rules.stopWords && (overReply || view.running) && words.isStop(text, polite = true)

    private fun stopsNow(text: String): Boolean = isStopWord(text, bargedOverReply)

    // ---------------------------------------------------------------- a coding agent's queue and blocks

    /** The queue's next turn followed straight on ([VoiceAgentView.turn] changed): the finished turn's reply is owed. */
    private fun noteTurnOver(previous: VoiceAgentView, v: VoiceAgentView) {
        val turnOver = previous.turn != null && v.turn != null && v.turn != previous.turn
        val fresh = v.replyKey != null && v.replyKey != baseline
        val reply = v.replyText
        if (!turnOver || !fresh || reply == null) return
        baseline = v.replyKey
        owed = spokenReply(reply)
    }

    private fun sayOwedNow(): Boolean {
        val reply = owed?.takeIf { phaseNow.interruptible } ?: return false
        io.silence()
        sayOwed(reply)
        return true
    }

    private fun sayOwed(reply: String) {
        owed = null
        io.speak(reply, SpeechKind.REPLY) { afterReply() }
    }

    /** The agent became unable to take a message (silence, and why), or able again (on by itself). */
    private fun blockChanged(previous: VoiceAgentView, v: VoiceAgentView): Boolean {
        val block = v.blocked
        val cleared = block == null && previous.blocked != null && phaseNow == blockShown
        when {
            block != null && block != previous.blocked -> showBlock(block)
            cleared -> {
                blockShown = null
                goOn()
            }
            else -> return false
        }
        return true
    }

    private fun showBlock(block: VoiceBlock) {
        turn.keep()
        io.silence()
        awaitingReply = false
        owed = null
        gates.key = null
        val failed = VoicePhase.Failed(block.reason, block.fix)
        blockShown = failed
        io.phaseState.value = failed
    }

    private fun blockedNow(): Boolean = view.blocked?.let { showBlock(it) } != null

    // ---------------------------------------------------------------- what next

    /** Decides what to do when nothing is in progress. */
    private fun next() {
        if (phaseNow == VoicePhase.Ended || phaseNow is VoicePhase.Paused || blockedNow()) return
        // A finished turn's reply that the queue's next turn followed straight on: said first.
        owed?.let { return sayOwed(it) }
        val v = view
        val approval = v.approval
        if (approval != null) {
            if (approvals.key != approval.key) return approvals.start(approval)
            // Already handled: a tap-only request waits for the tap.
            VoiceApprovals.tapReason(approval, words)?.let { io.phaseState.value = VoicePhase.TapApproval(approval, it) } ?: run {
                if (phaseNow !is VoicePhase.TapApproval) listen(approvals.step)
            }
            return
        }
        // A gate whose prompt was said waits on its card.
        v.gate?.let { return if (gates.key != it.key) gates.start(it) else gates.tapScreen() }
        if (v.questionId != null && v.questionId != questionId) {
            questionId = v.questionId
            return io.speak(v.question.orEmpty(), SpeechKind.PROMPT) { listen(ListenFor.MESSAGE) }
        }
        if (awaitingReply && !v.running && !sawRun) {
            // Sent; the run hasn't shown up yet.
            io.phaseState.value = VoicePhase.Working(words.sending)
            return
        }
        if (awaitingReply && !v.running) return finishTurn(v)
        if (v.running) {
            io.phaseState.value = VoicePhase.Working(statusText(v))
            maybeSayStatus(v)
            return
        }
        if (settings.autoListen) listen(ListenFor.MESSAGE) else io.phaseState.value = VoicePhase.Idle(words.tapToTalk)
    }

    /** The run for what was sent ended: say its reply, how it ended otherwise, or wait a moment for the reply. */
    private fun finishTurn(v: VoiceAgentView) {
        val reply = v.replyText
        val ending = v.ending
        val said = when {
            ending != null -> ending to SpeechKind.NOTICE
            v.replyKey != null && v.replyKey != baseline && reply != null -> spokenReply(reply) to SpeechKind.REPLY
            v.error != null -> words.fill(words.wentWrong, SpeechText.prepare(v.error, speechWords)) to SpeechKind.NOTICE
            else -> null
        }
        if (said != null) {
            awaitingReply = false
            runEndedAt = null
            io.speak(said.first, said.second) { afterReply() }
        } else {
            // The run ended and its reply isn't in the chat yet: wait a moment ([tick]).
            if (runEndedAt == null) runEndedAt = now()
            io.phaseState.value = VoicePhase.Working(words.finishing)
        }
    }

    /** A reply as said: Markdown made speech, unless the chat made it speech already ([VoiceRules.replySpoken]). */
    private fun spokenReply(markdown: String): String = if (rules.replySpoken) markdown else SpeechText.forVoice(markdown, speech = speechWords)

    private fun afterReply() {
        lastHeardAt = now()
        next()
    }

    private fun listen(purpose: ListenFor) {
        bargedOverReply = false
        val block = view.blocked
        when {
            phaseNow == VoicePhase.Ended || phaseNow is VoicePhase.Paused -> Unit
            !io.front -> pause(words.pausedBehind, PauseCause.BEHIND)
            // Never a microphone for an agent that can't take a message.
            block != null -> showBlock(block)
            purpose == ListenFor.MESSAGE -> turn.open()
            else -> io.openMic(purpose)
        }
    }

    override fun heardLevel(level: Float) = io.heardLevel(level)

    /** The voice finished saying utterance [id]. */
    fun spoken(id: Int) = io.spoken(id)

    /** The voice couldn't say utterance [id]. */
    fun speakFailed(id: Int, message: String, fix: VoiceFix = VoiceFix.RETRY) = io.speakFailed(id, message, fix)

    // ---------------------------------------------------------------- helpers

    /** What a barge-in during [p] listens for: over a gate's prompt, a no or an answer to fill in, never a message. */
    private fun purposeAfter(p: VoicePhase.Speaking): ListenFor = when {
        p.kind != SpeechKind.PROMPT -> ListenFor.MESSAGE
        approvals.key != null -> approvals.step
        gates.key != null -> view.gate?.takeIf { it.key == gates.key }?.let(::gatePurpose) ?: ListenFor.DENY
        else -> ListenFor.MESSAGE
    }

    /** The reply a turn running now answers after: in a coding agent's chat, the one before the turn's own message. */
    private fun baselineOf(v: VoiceAgentView, fallback: String? = v.replyKey): String? = if (v.turn != null) v.turnBaseline else fallback

    private fun statusText(v: VoiceAgentView): String = status.label(v) ?: words.thinking

    /** Says what the agent is doing, when spoken status is on and it changed, no more often than [VoiceRules.statusGapMs] allows. */
    private fun maybeSayStatus(v: VoiceAgentView): Boolean {
        if (!settings.spokenStatus || phaseNow !is VoicePhase.Working) return false
        val said = status.next(v, now()) ?: return false
        io.speak(said, SpeechKind.STATUS) { afterStatus() }
        return true
    }

    /** After a spoken status: a coding agent's chat listens once for a stop word; otherwise back to waiting. */
    private fun afterStatus() {
        if (rules.stopWords && view.running) listen(ListenFor.STOP) else next()
    }

    /** Markdown as speech, with "Code block." and the like in the same language. */
    private val speechWords = words.speech

    companion object {
        /** Listening with nothing heard for this long (after the last words or reply) turns the microphone off until a tap. */
        const val SILENCE_END_MS = 30_000L

        /** How often [tick] runs: a message goes at most this much after its pause. */
        const val TICK_MS = 250L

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
 *
 * Chinese and Japanese have no spaces, so over a reply or a status their characters count instead
 * ([interruptsUnspaced]). Over a prompt (an approval, a permission, a question) both rules must hold: an answer there
 * is only ever taken from what is plainly someone else's voice.
 */
internal object BargeIn {
    const val MIN_WORDS = 2

    fun interrupts(heard: String, saying: String): Boolean {
        val said = words(saying).toSet()
        return words(heard).count { it !in said } >= MIN_WORDS
    }

    /**
     * A single stop word ([VoiceWords.isStop]) said over a coding agent's status or reply: it interrupts too, unless
     * what's being said holds that word itself (its own voice coming back).
     */
    fun stops(heard: String, saying: String, voice: VoiceWords): Boolean {
        // Its own voice saying the phrase ("the bus stop") isn't the user: the phrase heard mustn't be in what's said.
        val echo = " ${VoiceWords.stopPhrase(saying)} ".contains(" ${VoiceWords.stopPhrase(heard)} ")
        return voice.isStop(heard, polite = true) && !echo
    }

    /** New characters that interrupt in a language without spaces, and how many of them must stand together. */
    private const val MIN_CHARACTERS = 4
    private const val MIN_TOGETHER = 3

    /** What a new word of a spaced script inside such text counts as ("打开Chrome吧"). */
    private const val WORD_CHARACTERS = 2

    /**
     * As [interrupts], for text that may hold Han or kana: at least [MIN_CHARACTERS] characters that aren't in what's
     * being said, [MIN_TOGETHER] of them in a row. A character isn't new when it stands beside the same neighbour in
     * [saying]. A recognizer that mishears Locus's own voice gets a character wrong here and there, not several in a row.
     * Numbers never count, as a recognizer writes them its own way ([EchoText]).
     */
    fun interruptsUnspaced(heard: String, saying: String): Boolean =
        if ((heard + saying).any(EchoText::unspaced)) interruptsAlike(EchoText.plain(heard), EchoText.plain(saying)) else interrupts(heard, saying)

    /** [interruptsUnspaced], both texts made alike. */
    private fun interruptsAlike(heard: String, saying: String): Boolean {
        val said = words(spacedOnly(saying)).toSet()
        val newWords = words(spacedOnly(heard)).count { it !in said }
        val new = newCharacters(characters(heard), characters(saying))
        val together = new.fold(0 to 0) { (run, best), isNew -> (if (isNew) run + 1 else 0).let { it to maxOf(best, it) } }.second
        return newWords >= MIN_WORDS || (together >= MIN_TOGETHER && new.count { it } + WORD_CHARACTERS * newWords >= MIN_CHARACTERS)
    }

    /** For each character of [heard], whether it is new to [saying]. */
    private fun newCharacters(heard: String, saying: String): List<Boolean> {
        val pairs = saying.zipWithNext().toSet()
        return heard.indices.map { i ->
            val before = i > 0 && (heard[i - 1] to heard[i]) in pairs
            val after = i < heard.lastIndex && (heard[i] to heard[i + 1]) in pairs
            heard[i] != GAP && !before && !after && (heard.count { it != GAP } > 1 || heard[i] !in saying)
        }
    }

    /** The Han and kana of [text]. A number leaves a [GAP], as what stands around it isn't together. */
    private fun characters(text: String): String = text.filter { it == GAP || EchoText.unspaced(it) }

    private const val GAP = EchoText.NUMBER

    private fun spacedOnly(text: String) = text.map { if (EchoText.unspaced(it)) ' ' else it }.joinToString("")

    /**
     * Whether [heard] over [p] is the user: two new words (or enough new characters), or with [stopWords] a stop word
     * over status or a reply. What is heard over a prompt would answer it, so it takes two new words, and in Chinese or
     * Japanese new characters too: a recognizer that puts commas elsewhere makes "words" of Locus's own prompt. There
     * the texts are also compared as they are, so making them alike only ever refuses more.
     */
    fun heardOver(heard: String, p: VoicePhase.Speaking, stopWords: Boolean, voice: VoiceWords): Boolean {
        val stoppable = stopWords && (p.kind == SpeechKind.STATUS || p.kind == SpeechKind.REPLY)
        val plainly = p.kind != SpeechKind.PROMPT || (interrupts(heard, p.text) && interruptsAlike(heard, p.text))
        val interrupts = plainly && interruptsUnspaced(heard, p.text)
        return interrupts || (stoppable && stops(heard, p.text, voice))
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
