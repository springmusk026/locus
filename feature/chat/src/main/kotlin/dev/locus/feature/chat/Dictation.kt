package dev.locus.feature.chat

import androidx.compose.ui.text.TextRange
import dev.locus.feature.chat.voice.EarsListener
import dev.locus.feature.chat.voice.HearError
import dev.locus.feature.chat.voice.Heard
import dev.locus.feature.chat.voice.VoiceEars
import dev.locus.feature.chat.voice.VoiceFix
import dev.locus.feature.chat.voice.VoiceSession
import dev.locus.feature.chat.voice.VoiceWords
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What dictation in the message box is doing; the strip over the box draws this ([DictationStrip]). */
internal sealed interface DictationState {
    data object Off : DictationState

    /** The microphone is on. [partial]: what is being said and isn't in the box yet. [finishing]: Stop was tapped, the last words are awaited. */
    data class Listening(val partial: String = "", val finishing: Boolean = false) : DictationState

    /** It stopped by itself; [message] says why and [fix] what helps. */
    data class Stopped(val message: String, val fix: VoiceFix = VoiceFix.RETRY) : DictationState

    /** The microphone was refused. */
    data object NeedsMic : DictationState
}

/** The recognizer with what dictation holds while it listens: audio focus and its turn at the microphone. */
internal interface DictationMic : VoiceEars {
    /** Before the first session of a dictation. */
    fun take()

    /** After the last one: the recognizer is let go too. */
    fun release()

    /** A call is going on: it gets the microphone, and the recognizer only silence. */
    val inCall: Boolean
}

/**
 * Dictation into the message box (docs/design/voice-mode.md, "Dictation in the message box"): one recognition session
 * after another, or one that gives its words in parts, until the user stops it. Each final part goes to [insert] at once;
 * what is only shown so far goes there when it ends, however it ends. Pure and single-threaded, as [VoiceSession].
 */
internal class Dictation(
    private val mic: DictationMic,
    private val now: () -> Long,
    private val words: VoiceWords,
    /** Another app needs the sound or the microphone. */
    private val interrupted: String,
    private val insert: (String) -> Unit,
    /** No recognizer works here: true when the phone's own dictation screen was opened instead. */
    private val elsewhere: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow<DictationState>(DictationState.Off)
    val state: StateFlow<DictationState> = _state

    val on: Boolean get() = _state.value is DictationState.Listening
    private val finishing: Boolean get() = (_state.value as? DictationState.Listening)?.finishing == true

    /** It listens and Stop wasn't tapped. */
    val goesOn: Boolean get() = on && !finishing

    private val session = SessionWords()
    private var anyWords = false
    private var startedAt = 0L
    private var wordsAt = 0L
    private var listenedAt = 0L

    /** The recognizer was asked for its last words then. */
    private var stoppedAt: Long? = null

    /** The next session starts then: right after a failure recognizers answer "busy". */
    private var retryAt: Long? = null

    /** Failures in a row that say nothing about the user's silence. */
    private var failures = 0

    fun start() {
        if (on) return
        session.reset()
        anyWords = false
        failures = 0
        startedAt = now()
        wordsAt = now()
        listenedAt = now()
        _state.value = DictationState.Listening()
        mic.take()
        // A call that holds the audio focus ends it right here.
        if (on && mic.inCall) focusLost(transient = false)
        if (on) listen()
    }

    /** The Stop button: the recognizer gives its last words first; a second tap doesn't wait for them. */
    fun stop() {
        val shown = _state.value as? DictationState.Listening ?: return
        if (shown.finishing || retryAt != null) return finish()
        _state.value = shown.copy(finishing = true)
        stoppedAt = now()
        mic.stop()
    }

    /** Ends it now, with what is shown so far put in the box; what the recognizer still says is dropped. */
    fun finish() {
        if (on) end(DictationState.Off)
    }

    /** Shows [state] instead of why it stopped (none, or the refused microphone). */
    fun show(state: DictationState) {
        if (!on) _state.value = state
    }

    /** A call, or another app's sound. A recognizer may take the audio focus itself as it starts: that isn't one. */
    fun focusLost(transient: Boolean) {
        val own = transient && now() - listenedAt < VoiceSession.RECOGNIZER_FOCUS_MS
        if (on && !own) end(DictationState.Stopped(interrupted))
    }

    fun tick() {
        if (!on) return
        when {
            mic.inCall -> focusLost(transient = false)
            stoppedAt?.let { now() - it >= STOP_WAIT_MS } == true -> finish()
            // Forgotten, or a television in the room.
            now() - wordsAt >= SILENCE_MS || now() - startedAt >= LONGEST_MS -> end(DictationState.Stopped(words.pausedSilence))
            retryAt?.let { now() >= it } == true -> listen()
        }
    }

    private fun listen() {
        retryAt = null
        session.reset()
        listenedAt = now()
        mic.listen(patient = true)
    }

    /** [text] is final: into the box with it, and on. [whole]: it is the result of the session, not one part of it. */
    private fun part(text: String, whole: Boolean = false) {
        val added = session.final(text, whole)
        (_state.value as? DictationState.Listening)?.let { _state.value = it.copy(partial = "") }
        if (added.isBlank()) return
        anyWords = true
        failures = 0
        wordsAt = now()
        insert(added)
    }

    private fun end(next: DictationState) {
        val last = session.final("")
        stoppedAt = null
        retryAt = null
        _state.value = next
        mic.release()
        if (last.isNotBlank()) insert(last)
    }

    private fun failed(error: HearError) {
        // Words shown and then given up on ("no match") were said all the same.
        part("")
        if (error != HearError.NoSpeech) failures++
        when {
            finishing -> finish()
            error is HearError.Failed || error == HearError.Permission || failures > MOST_FAILURES -> giveUp(error)
            else -> retryAt = now() + RETRY_MS
        }
    }

    private fun giveUp(error: HearError) {
        val stopped = when (error) {
            is HearError.Failed -> DictationState.Stopped(error.message, error.fix)
            HearError.Busy -> DictationState.Stopped(words.recognizerBusy)
            else -> DictationState.Stopped(words.listeningStopped)
        }
        // Not a passing trouble: nothing on this phone listens for Locus in place.
        val useless = !anyWords && (stopped.fix == VoiceFix.SPEECH_SETTINGS || error == HearError.Permission || error == HearError.NothingHeard)
        end(DictationState.Off)
        if (!useless || !elsewhere()) _state.value = stopped
    }

    val listener: EarsListener = object : EarsListener {
        override fun heardPartial(text: String) {
            val shown = _state.value as? DictationState.Listening ?: return
            // Recognizers repeat a partial while nothing new is said.
            if (!session.shows(text)) return
            wordsAt = now()
            _state.value = shown.copy(partial = session.partial)
        }

        override fun heardSegment(text: String) {
            if (on) part(text)
        }

        override fun heardEnd() = heard("")

        override fun heard(text: String) {
            if (!on) return
            part(text, whole = true)
            if (finishing) finish() else listen()
        }

        override fun hearFailed(error: HearError) {
            if (on) failed(error)
        }
    }

    companion object {
        /** Without a new word for this long the microphone goes off. */
        const val SILENCE_MS = 60_000L

        /** The longest one dictation listens. */
        const val LONGEST_MS = 30 * 60_000L

        /** How long a stopped recognizer gets to give its last words. */
        const val STOP_WAIT_MS = 2_000L
        const val RETRY_MS = 250L
        const val MOST_FAILURES = 3

        /** How often [tick] runs. */
        const val TICK_MS = 250L
    }
}

/**
 * The words of one recognition session: the final ones so far, and what is shown after them ([partial]). Android gives
 * each part once (`onSegmentResults`), but some recognizers repeat the earlier parts in the next one. The user may say the
 * same thing twice too, so a part that begins as the earlier ones isn't enough to cut them off ([repeats]).
 */
internal class SessionWords {
    private var parts = ""

    /**
     * Whether the recognizer repeats its earlier parts: its first partial after a part has them all at once. Words said
     * again grow up to them instead, which settles it for the session. Null: not known yet.
     */
    private var repeats: Boolean? = null

    var partial = ""
        private set

    /** The recognizer shows [text]. False: nothing new. */
    fun shows(text: String): Boolean {
        val said = text.trim()
        if (partial.isEmpty() && repeats != false) learn(said)
        val added = if (repeats == true) addedWords(parts, said) else said
        if (added.isEmpty() || added == partial) return false
        partial = added
        return true
    }

    private fun learn(said: String) {
        val before = letters(parts)
        val now = letters(said)
        if (before.isEmpty() || now.isEmpty()) return
        if (!now.startsWith(before)) repeats = false else if (before.length >= REPEATED) repeats = true
    }

    /**
     * [text] is final: what it adds. Empty, a recognizer that showed words and then gave none: the shown ones count.
     * [whole]: the session's own result, which Android documents as everything since it began (`onResults`).
     */
    fun final(text: String, whole: Boolean = false): String {
        val said = text.trim()
        // Beginning as what was just shown, it is the last part only.
        val lastPart = repeats == false && partial.isNotEmpty() && letters(said).startsWith(letters(partial))
        val added = when {
            said.isEmpty() -> partial
            repeats == true || (whole && !lastPart) -> addedWords(parts, said)
            else -> said
        }
        parts = Heard.join(parts, added)
        partial = ""
        return added
    }

    fun reset() {
        parts = ""
        partial = ""
        repeats = null
    }
}

/** So many letters said twice in a row can be the recognizer repeating itself; fewer are the user ("no, no"). */
private const val REPEATED = 12

private const val PUNCTUATION = ".,!?;:…。，！？；：、،؛؟"

private fun letters(text: String) = text.filter { it.isLetterOrDigit() }.lowercase()

/** [words] without the session's [earlier] parts, which the recognizer may write its own way ("Call mum." for "call mum"). */
private fun addedWords(earlier: String, words: String): String {
    val before = letters(earlier)
    if (before.length < REPEATED || !letters(words).startsWith(before)) return words
    var end = 0
    while (letters(words.take(end)).length < before.length) end++
    return words.drop(end).trimStart { it.isWhitespace() || it in PUNCTUATION }
}

/**
 * [words] to put into [text] at the cursor, with the spaces they need around them; nothing selected is replaced. Gives
 * the piece and where it goes.
 */
internal fun dictatedPiece(text: String, selection: TextRange, words: String): Pair<Int, String> {
    val at = selection.max.coerceIn(0, text.length)
    val before = text.substring(0, at).takeLast(1)
    val after = text.substring(at).take(1)
    // Joined with one character on either side, so Chinese and Japanese get no space.
    val start = if (before.isBlank()) words else Heard.join(before, words).drop(1)
    val spaced = after.isNotBlank() && after !in PUNCTUATION && Heard.join(words, after).length > words.length + 1
    return at to if (spaced) "$start " else start
}
