package dev.locus.feature.chat

import android.content.Context
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.speech.VoiceFocus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.voice.MicTurn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The reply being read aloud: [key] is its row in chat [chatId]. */
internal data class ReadingReply(val chatId: String, val key: String)

/** How far a reply was read. */
@Stable
internal class ReadingPlace {
    /** Null while it's being prepared. */
    var text by mutableStateOf<SpokenText?>(null)

    /** The sentence being said, or to go on from. */
    var sentence by mutableIntStateOf(0)
        private set

    /** The last sentence of what is being said in one go: the own voice may say several short paragraphs at once. */
    private var upTo by mutableIntStateOf(0)

    /** Where a skip by paragraph goes; null at that end. */
    val back: Int? get() = text?.back(sentence)
    val forward: Int? get() = text?.forward(upTo)

    fun moveTo(first: Int, last: Int = first) {
        sentence = first
        upTo = last
    }
}

/**
 * The app's one reader of replies aloud (docs/design/voice-mode.md, "Read aloud"), with the user's own voice ([own])
 * when it's on, else the phone's. It belongs to no chat: opening another screen leaves it reading, and starting another
 * reply replaces the one before. It holds audio focus while it reads, whichever voice does: a call or another sound, of
 * Locus's own too, pauses it, and it goes on by itself when that was for a moment. Main thread only.
 */
@Stable
internal class ReadAloud(
    private val context: Context,
    private val scope: CoroutineScope,
    private val own: OwnSpeech? = null,
    private val report: (String) -> Unit,
) {
    var reading by mutableStateOf<ReadingReply?>(null)
        private set

    /** By the user, or while something else has the sound. */
    var paused by mutableStateOf(false)
        private set

    val place = ReadingPlace()

    private val system = ReadAloudSystemVoice(context, scope)
    private val focus by lazy {
        val back = {
            away = false
            if (waiting) go(ask = false)
        }
        VoiceFocus(context, quietWhenUnplugged = true, gained = back, lost = ::soundTaken)
    }

    private val screen = mutableStateOf(true)

    /** Paused by the user off screen, with the sound kept: Android 15+ wouldn't give it back there for the lock screen's play. */
    private var held = false

    /** A call, or another app for a moment, has the sound; it comes back by itself. */
    private var away = false

    /**
     * Whether Locus is on screen. Android 17 lets it start no sound from elsewhere without a service, so the own voice stops
     * as Locus is left rather than go on paying for speech nobody hears, also one that waits for a call to end; what is
     * played from the lock screen then has the phone's voice, which plays in the engine's app and goes on. A reply the user
     * paused makes no sound, and waits.
     */
    var onScreen: Boolean
        get() = screen.value
        set(value) {
            screen.value = value
            val sounds = !paused || waiting
            when {
                // The sound can be asked for again.
                value -> if (held) interrupted(transient = false)
                withOwn && sounds -> stop()
            }
        }

    /** Paused for something that ends by itself (a call): it goes on when the sound is free again. */
    private var waiting = false

    /** The own voice reads this reply; once it failed, the phone's reads the rest. */
    private var withOwn = false
    private var markdown = ""

    /** Where the reading begins, until the text is there. */
    private var begin: ReadFrom? = null
    private var voice = VoiceSettings()
    private var job: Job? = null

    /** Reads [markdown] [from] there, else from the start, in place of what was being read. [voice]: Settings → Voice, for this reply's chat. */
    fun start(reply: ReadingReply, markdown: String, voice: VoiceSettings, from: ReadFrom? = null) {
        // Dictation would write down what is read.
        MicTurn.giveWay()
        this.voice = voice
        own?.settings = voice
        withOwn = own?.on == true
        this.markdown = markdown
        begin = from
        place.text = null
        place.moveTo(0)
        reading = reply
        go()
    }

    fun stop() {
        job?.cancel()
        job = null
        waiting = false
        held = false
        paused = false
        reading = null
        place.text = null
        markdown = ""
        own?.forget()
        focus.abandon()
        system.shutdown()
    }

    /** The user's pause: whoever played before may go on, except off screen ([held]). */
    fun pause() {
        if (held || reading == null) return
        val keep = !onScreen && !paused
        interrupted(transient = keep)
        held = keep
        waiting = false
    }

    /** Goes on from the sentence it was paused in. */
    fun resume() {
        if (reading == null || !paused) return
        if (away && !onScreen) {
            // Android wouldn't give the sound there, and nothing is read over a call: it goes on after.
            held = false
            waiting = true
        } else {
            go()
        }
    }

    /** To another sentence ([ReadingPlace.back], [ReadingPlace.forward]); a paused reply stays paused there. */
    fun skipTo(sentence: Int) {
        if (reading == null) return
        place.moveTo(sentence)
        if (!paused) go(ask = false, settleMs = SKIP_SETTLE_MS)
    }

    /**
     * What Settings → Voice says now for the reply's chat. Another own voice, or none (switched off, or the chat moved to
     * a model on this phone), reads on from this sentence, and nothing more goes to the one before. At another speed the
     * phone's voice says the sentence again; the own voice's next piece has it.
     */
    fun follow(voice: VoiceSettings) {
        val before = this.voice
        this.voice = voice
        if (reading == null) return
        own?.settings = voice
        val otherVoice = voice.own != before.own && (voice.own.ready || before.own.ready)
        if (otherVoice) {
            job?.cancel()
            withOwn = own?.on == true
        }
        val sayAgain = voice.rate != before.rate && !withOwn
        if (!paused && (otherVoice || sayAgain)) go(ask = false, settleMs = if (otherVoice) VOICE_SETTLE_MS else 0)
    }

    /** A chat was opened: an own voice that was given up on gets another chance with the next reply. */
    fun retryOwnVoice() {
        own?.tryAgain()
    }

    /** What is [held] stays so for a moment's loss: the sound comes back, and is given back once Locus is open. */
    private fun soundTaken(transient: Boolean) {
        away = transient
        if (!held || !transient) interrupted(transient)
    }

    /** Pauses: something else has the sound now ([transient]: for a moment), or the user wants quiet. */
    private fun interrupted(transient: Boolean) {
        if (reading == null) return
        job?.cancel()
        paused = true
        // What the user paused doesn't go on by itself.
        waiting = transient && !held
        held = false
        if (!transient) {
            away = false
            focus.abandon()
        }
    }

    /**
     * Says the reply from its place on. [ask]: for the sound; not when it is held already, which Android refuses off
     * screen. [settleMs]: how long the own voice waits before it asks its provider for anything.
     */
    private fun go(ask: Boolean = true, settleMs: Long = 0) {
        job?.cancel()
        waiting = false
        paused = false
        val has = held
        held = false
        // During a call this pauses it at once ([interrupted]).
        if (ask && !has) {
            away = false
            focus.request()
        }
        if (!paused) job = scope.launch { read(settleMs) }
    }

    private suspend fun read(settleMs: Long) {
        val text = place.text ?: prepared(context, markdown, begin).let { (whole, first) ->
            place.moveTo(first)
            whole.also { place.text = it }
        }
        if (!onScreen) withOwn = false
        var from: Int? = if (text.isEmpty) null else place.sentence
        if (from != null && withOwn) {
            from = own?.say(text, from, settleMs) { place.moveTo(it.first, it.last) }
            withOwn = false
            from?.let { place.moveTo(it) }
        }
        val trouble = from?.let { system.say(text, it, voice.rate, place::moveTo) }
        stop()
        trouble?.let(report)
    }

    private companion object {
        /** Long enough that several skips in a row ask for one clip, short enough not to be felt as a wait. */
        const val SKIP_SETTLE_MS = 300L

        /** Settings saves the model's and the voice's name as they are typed: a half-typed one isn't asked for. */
        const val VOICE_SETTLE_MS = 1_500L
    }
}

/** What is said for [markdown], and the sentence to begin with. */
private suspend fun prepared(context: Context, markdown: String, from: ReadFrom?): Pair<SpokenText, Int> {
    val words = speechWords(context.resources)
    val spoken = { text: String -> SpokenText.of(SpeechText.prepare(text, words), words.secret) }
    return withContext(Dispatchers.Default) { spoken(markdown).let { it to (from?.sentence(it, spoken) ?: 0) } }
}

/** The app's reader ([ReadAloudHost]); null where there is none (previews, a screen's test). */
@Suppress("CompositionLocalAllowlist")
internal val LocalReadAloud = staticCompositionLocalOf<ReadAloud?> { null }

/** Read aloud as chat [chatId]'s rows use it: whether one is being read, and its Read aloud and Stop. */
@Stable
internal class ChatReadAloud(private val reader: ReadAloud?, private val chatId: String) {
    var voice: VoiceSettings = VoiceSettings()

    fun reads(key: String): Boolean = reader?.reading == ReadingReply(chatId, key)

    val available: Boolean get() = reader != null

    fun toggle(key: String, markdown: String) {
        if (reads(key)) reader?.stop() else start(key, markdown)
    }

    /** Reads the reply from [from] on, else from its start. */
    fun start(key: String, markdown: String, from: ReadFrom? = null) {
        reader?.start(ReadingReply(chatId, key), markdown, voice, from)
    }

    fun runStarted() {
        if (reader?.reading?.chatId == chatId) reader.stop()
    }

    fun opened() {
        reader?.retryOwnVoice()
    }
}

/**
 * Chat [chatId]'s [ChatReadAloud], with [voice] for its replies. A run that starts while the chat is open stops a reply of
 * this chat; one that was [running] already doesn't, nor does another chat's. [running] is null until it's known.
 */
@Composable
internal fun rememberChatReadAloud(chatId: String?, running: Boolean?, voice: VoiceSettings): ChatReadAloud {
    val reader = LocalReadAloud.current
    val aloud = remember(reader, chatId) { ChatReadAloud(reader, chatId.orEmpty()) }
    aloud.voice = voice
    DisposableEffect(aloud) {
        aloud.opened()
        onDispose {}
    }
    val before = remember(aloud) { arrayOf(running) }
    LaunchedEffect(aloud, running) {
        if (running == true && before[0] == false) aloud.runStarted()
        before[0] = running
    }
    return aloud
}

/** Under a reply being read: "Reading…" or "Paused", and a Stop button. */
@Composable
internal fun ReadingChip(onStop: () -> Unit) {
    val paused = LocalReadAloud.current?.paused == true
    Row(verticalAlignment = Alignment.CenterVertically) {
        LocusChip(
            stringResource(if (paused) R.string.chat_readaloud_paused else R.string.chat_readaloud_reading),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }, tone = if (paused) Tone.Neutral else Tone.Brand, dot = true,
        )
        TextButton(onClick = onStop, contentPadding = PaddingValues(horizontal = Spacing.sm)) { Text(stringResource(R.string.chat_readaloud_stop)) }
    }
}
