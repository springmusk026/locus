package dev.locus.feature.chat.voice

import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings

/**
 * One message as it is being said (docs/design/voice-mode.md, "Pausing to think"). A recognizer ends its session at the
 * first pause, so this joins what several sessions heard and decides when the message is whole: after [PAUSE_MS] without
 * a new word, at a tap, or when the held circle is let go ([VoiceSettings.pause]). It never depends on the recognizer
 * keeping to a silence length. The microphone goes off by itself after [SILENCE_MS] without a word, or after [LONGEST_MS]
 * of one message, and the words are kept.
 */
internal class VoiceTurn(
    private val io: VoiceDevices,
    ears: VoiceEars,
    private val now: () -> Long,
    private val settings: () -> VoiceSettings,
    /** The message is whole. */
    private val send: (String) -> Unit,
    /** A recognition session ended and nothing was said at all. */
    private val nothing: () -> Unit,
    /** The microphone goes off with the words kept ([keep]). */
    private val park: () -> Unit,
) {
    val mic = TurnMic(io, ears, now)

    private var said = Heard()

    /** Words kept over a pause or a failure: they go with new words or a tap, never by themselves. */
    private var held = false

    /** The circle is held down: nothing is sent before it is let go. */
    var holding = false

    /** The user said they are done: a tap, or the circle let go. */
    private var finishing = false
    private var startedAt = 0L
    private var wordsAt = 0L

    /** What was said and not sent. */
    val unsent: String get() = said.text

    /** Something was said before what the recognizer hears now. */
    val hadWords: Boolean get() = said.before.isNotEmpty() || said.parts.isNotEmpty()

    /** The words kept while the microphone is off ([keep]). */
    val kept: String get() = if (held) unsent else ""

    /** Nothing is sent just because the recognizer stopped. */
    private val patient: Boolean get() = holding || held || settings().pause != VoicePause.QUICK

    /** The user is done: they said so, or their pause did. */
    private val due: Boolean
        get() = finishing || (!holding && !held && settings().pause == VoicePause.LONGER && now() - wordsAt >= PAUSE_MS)

    /** Too long without a word, or too long altogether: the microphone goes off. */
    private val spent: Boolean get() = patient && (now() - wordsAt >= SILENCE_MS || now() - startedAt >= LONGEST_MS)

    /** Opens the microphone for a message: a new one, or the one that was [kept]. */
    fun open() {
        keep(kept)
        io.openMic(ListenFor.MESSAGE, unsent, patient)
    }

    fun partial(text: String) {
        if (text.isBlank()) return
        // Recognizers repeat a partial while nothing new is said.
        take(text) { it.copy(partial = text.trim()) }
        mic.speech()
    }

    /** A part of the message, final; the recognizer goes on listening. */
    fun segment(text: String) {
        mic.quiet()
        take(text) { it.part(text.trim()) }
    }

    /** The recognition session ended with [text]: all it heard, or nothing. */
    fun result(text: String) {
        segment(text)
        ended()
    }

    /** The recognizer gave up. True: handled here, as there are words to go on with, or a tap or a pause that ends them. */
    fun failed(error: HearError): Boolean {
        val passing = error == HearError.NoSpeech || error == HearError.NothingHeard || error == HearError.Busy
        val handled = unsent.isNotEmpty() && (passing || due)
        if (handled) ended(failed = true) else keep()
        return handled
    }

    /** Done talking (a tap, or the circle let go): it goes with the recognizer's last words, or at once when it hears none. */
    fun finish() {
        val again = finishing
        finishing = true
        if (unsent.isNotEmpty() && (again || mic.silent)) endNow() else mic.stop()
    }

    /** The microphone goes off mid-message, or the screen was recreated: [words] stay, for [open]. Empty: a new message. */
    fun keep(words: String = unsent) {
        said = Heard(before = words)
        held = words.isNotEmpty()
        finishing = false
        startedAt = now()
        wordsAt = now()
        mic.reset()
    }

    fun tick() {
        val waiting = unsent.isNotEmpty() && patient && (due || spent)
        when {
            mic.stopping -> if (mic.gaveUp) endNow()
            waiting && mic.silent -> endNow()
            // Someone just started to talk: their words come first. A noise that isn't words doesn't hold it for long.
            waiting -> if (said.partial.isNotEmpty() || !mic.justHeard) mic.stop()
            mic.retryDue -> mic.listenOn()
            // A recognizer that never ends its session in a noisy room.
            now() - wordsAt >= STUCK_MS -> mic.stop()
        }
    }

    // ----------------------------------------------------------------

    /** Takes [text] into the words with [change]. */
    private fun take(text: String, change: (Heard) -> Heard) {
        if (text.isNotBlank() && !said.sameAsLast(text)) {
            wordsAt = now()
            held = false
        }
        said = change(said)
        io.phaseState.value = VoicePhase.Listening(unsent, ListenFor.MESSAGE)
    }

    private fun ended(failed: Boolean = false) {
        mic.reset()
        said = said.settled()
        when {
            unsent.isEmpty() -> {
                // A tap meant "done" and there was nothing: the next words aren't sent early for it.
                finishing = false
                nothing()
            }
            due || !patient -> send(unsent)
            spent -> park()
            failed -> mic.retry()
            else -> mic.listenOn()
        }
    }

    private fun endNow() {
        mic.cancel()
        ended()
    }

    companion object {
        /** Silence after the last word that ends a message: a 3 s pause to think, and some room for a slow recognizer. */
        const val PAUSE_MS = 4_000L

        /** Without a new word for this long, a message that waits for a tap stops listening and is kept. */
        const val SILENCE_MS = 30_000L

        /** The longest one message listens (a television in the room): then the microphone goes off and it is kept. */
        const val LONGEST_MS = 5 * 60_000L

        /** A session without a new word for this long is ended, whatever the recognizer hears. */
        const val STUCK_MS = 60_000L
    }
}

/** The recognizer as a [VoiceTurn] uses it: one session after another, and what is known about the one running. */
internal class TurnMic(private val io: VoiceDevices, private val ears: VoiceEars, private val now: () -> Long) {
    /** This recognizer says when it hears something, so its silence means there was none. */
    private var tells = false

    /** Someone started to talk then, and it hasn't ended in final words yet. */
    private var speechAt: Long? = null

    /** The recognizer was asked to stop then; one that never answers isn't waited for. */
    private var stoppedAt: Long? = null

    /** The next session starts then. */
    private var retryAt: Long? = null

    val stopping: Boolean get() = stoppedAt != null
    val gaveUp: Boolean get() = stoppedAt?.let { now() - it >= STOP_WAIT_MS } ?: false
    val retryDue: Boolean get() = retryAt?.let { now() >= it } ?: false

    /** Nothing can be lost by ending the session now: it isn't in the middle of a word, or of a sound it took for one. */
    val silent: Boolean get() = retryAt != null || (tells && speechAt == null)

    /** A sound started that may still become words. */
    val justHeard: Boolean get() = speechAt?.let { now() - it < NOISE_MS } ?: false

    /** The recognizer noticed someone starting to talk. */
    fun speech() {
        tells = true
        if (speechAt == null) speechAt = now()
    }

    /** What was being said is final. */
    fun quiet() {
        speechAt = null
    }

    fun stop() {
        if (stoppedAt == null) stoppedAt = now()
        ears.stop()
    }

    fun cancel() = ears.cancel()

    fun listenOn() {
        reset()
        io.reopenMic(patient = true)
    }

    /** Listens again in a moment: right after a failure, recognizers answer "busy". */
    fun retry() {
        retryAt = now() + RETRY_MS
    }

    fun reset() {
        speechAt = null
        stoppedAt = null
        retryAt = null
        io.levelState.value = 0f
    }

    private companion object {
        /** A sound with no words after this long is a noise. */
        const val NOISE_MS = 10_000L

        /** How long a stopped recognizer gets to give its last words. */
        const val STOP_WAIT_MS = 2_000L

        const val RETRY_MS = 250L
    }
}

/**
 * The words of a [VoiceTurn]: from the recognition sessions [before] this one, this one's final [parts], and its [partial].
 */
internal data class Heard(val before: String = "", val parts: String = "", val partial: String = "") {
    val text: String get() = join(before, within(partial))

    /** [words] became final. Empty, a recognizer that showed words and then gave none: the shown ones count. */
    fun part(words: String): Heard = copy(parts = within(words.ifEmpty { partial }), partial = "")

    /** The recognition session is over. */
    fun settled(): Heard = Heard(before = text)

    /** [words] are what was heard already, however they are written now ("Call mum." for "call mum"). */
    fun sameAsLast(words: String): Boolean = partial.isNotEmpty() && plain(words) == plain(partial)

    /** [parts] with [words] after them, or [words] alone when the recognizer repeats its earlier parts in them. */
    private fun within(words: String): String {
        val earlier = plain(parts)
        return if (earlier.length >= REPEATED && plain(words).startsWith(earlier)) words else join(parts, words)
    }

    companion object {
        /** So many letters said twice in a row are the recognizer repeating itself, not the user ("no, no"). */
        private const val REPEATED = 12

        private fun plain(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

        /** [a] and [b] with a space, or without one in Chinese and Japanese. */
        fun join(a: String, b: String): String = when {
            a.isEmpty() || b.isEmpty() -> a + b
            unspaced(a.last()) || unspaced(b.first()) -> a + b
            else -> "$a $b"
        }

        private fun unspaced(c: Char): Boolean = when (Character.UnicodeBlock.of(c)) {
            Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS, Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION,
            Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS, Character.UnicodeBlock.HIRAGANA, Character.UnicodeBlock.KATAKANA,
            -> true
            else -> false
        }
    }
}
