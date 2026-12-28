package dev.locus.feature.chat

import android.content.Context
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.locus.core.data.speech.AndroidSpeechPlayer
import dev.locus.core.data.speech.OwnVoiceSpeech
import dev.locus.core.data.speech.SpeechPlayer
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.Tone
import dev.locus.core.llm.SpeechException
import dev.locus.core.llm.SpeechProblem
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.VoiceSettings
import dev.locus.core.ui.text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

/**
 * Says text with the user's own voice (docs/design/voice-mode.md, "Your own voice"), for voice mode and Read aloud
 * both. Everything that leaves the phone to be spoken goes through [say], which takes credentials out first. Used on
 * one thread; cancelling [say] stops the request and the sound, and nothing plays after.
 */
internal class OwnSpeech(
    /** [OwnVoiceSpeech.audio]: throws only [SpeechException]. */
    private val fetch: suspend (OwnVoice, String) -> ByteArray,
    private val player: SpeechPlayer,
    /** Told the first time the own voice fails; not again until the settings change. */
    private val onFailed: (SpeechProblem) -> Unit,
) {
    var settings: VoiceSettings = VoiceSettings()
        set(value) {
            if (value.own != field.own) {
                tryAgain()
                forget()
            }
            field = value
        }

    /** It failed in a way that asking again won't mend (a refused key, no credit, no audio): the phone's voice from now on. */
    private var gaveUp = false
    private var told = false

    /**
     * The clips of a reply being read that were asked for last: the one before, the one playing and the one after. Going
     * on after a pause, or a step back, doesn't pay for them again. In memory only.
     */
    private val kept = LinkedHashMap<String, ByteArray>()

    val on: Boolean get() = settings.own.ready && !gaveUp

    /**
     * Says [text], credentials as [secret], a few sentences at a time, fetching the next piece while one plays. Returns
     * null once all is said, or what is left for the phone's voice, from the piece that failed on.
     */
    suspend fun say(text: String, secret: String): String? {
        val pieces = SpeechText.chunks(SpeechSecrets.clean(text, secret), PIECE)
        val said = sayPieces(pieces)
        return if (said == pieces.size) null else pieces.drop(said).joinToString(" ")
    }

    /**
     * [say] for a reply that can be paused and skipped: says [text] from sentence [from] on, telling [playing] of each
     * piece as it begins. Returns the sentence the phone's voice has to go on from, or null once all is said. Unless
     * the first piece is still here it is asked for after [settleMs], so taps in a row on the way ask for nothing.
     */
    suspend fun say(text: SpokenText, from: Int, settleMs: Long = 0, playing: (SpokenPiece) -> Unit): Int? {
        // Short paragraphs share a request, as in the other [say].
        val pieces = text.pieces(from, PIECE, joined = true)
        if (pieces.firstOrNull()?.text !in kept) delay(settleMs)
        return pieces.getOrNull(sayPieces(pieces.map { it.text }, keep = true) { playing(pieces[it]) })?.first
    }

    /** The reply is over: its clips go. */
    fun forget() = kept.clear()

    /** A chat was opened: a voice that was given up on gets another chance. */
    fun tryAgain() {
        gaveUp = false
        told = false
    }

    /** How many of [pieces] were said; [playing] is told of each as it begins. */
    private suspend fun sayPieces(pieces: List<String>, keep: Boolean = false, playing: (Int) -> Unit = {}): Int = coroutineScope {
        var next: Deferred<Clip>? = pieces.firstOrNull()?.let { fetching(it, keep) }
        var said = 0
        while (next != null) {
            val clip = next.await()
            next = if (clip.failed == null) pieces.getOrNull(said + 1)?.let { fetching(it, keep) } else null
            if (clip.failed == null) playing(said)
            val problem = clip.failed ?: play(clip.audio)
            if (problem == null) {
                said++
            } else {
                next?.cancel()
                next = null
                failed(problem)
            }
        }
        said
    }

    private class Clip(val audio: ByteArray, val failed: SpeechProblem? = null)

    private fun CoroutineScope.fetching(piece: String, keep: Boolean): Deferred<Clip> = async {
        try {
            val audio = kept.remove(piece) ?: fetch(settings.own, piece)
            if (keep) keep(piece, audio)
            Clip(audio)
        } catch (e: SpeechException) {
            Clip(ByteArray(0), e.problem)
        }
    }

    private fun keep(piece: String, audio: ByteArray) {
        kept[piece] = audio
        if (kept.size > KEPT) kept.remove(kept.keys.first())
    }

    private suspend fun play(audio: ByteArray): SpeechProblem? = try {
        player.play(audio, settings.rate)
        null
    } catch (e: SpeechException) {
        e.problem
    }

    private fun failed(problem: SpeechProblem) {
        gaveUp = !problem.passing
        if (told) return
        told = true
        onFailed(problem)
    }

    private companion object {
        /** The strictest input limit found (Groq's Orpheus takes 200 characters); short pieces also start sooner. */
        const val PIECE = 200
        const val KEPT = 3
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface OwnSpeechEntryPoint {
    fun ownVoiceSpeech(): OwnVoiceSpeech
}

/** Looked up when something is said, not when the screen is drawn: previews have no app graph. */
private fun ownVoiceSpeech(context: Context): OwnVoiceSpeech =
    EntryPointAccessors.fromApplication(context.applicationContext, OwnSpeechEntryPoint::class.java).ownVoiceSpeech()

/**
 * The message for the own voice's first failure on a screen. A model that was switched off stays off, so that is said
 * once ([firstTimeGone]) and not in every chat: null after that.
 */
internal fun ownVoiceFailedText(resources: Resources, problem: SpeechProblem, firstTimeGone: () -> Boolean): String? = when {
    problem != SpeechProblem.RETIRED -> resources.getString(R.string.chat_own_voice_failed, problem.text(resources))
    firstTimeGone() -> resources.getString(R.string.chat_own_voice_retired)
    else -> null
}

/** This screen's [OwnSpeech], following [voice]; its first failure shows as a message. */
@Composable
internal fun rememberOwnSpeech(voice: VoiceSettings): OwnSpeech {
    val context = LocalContext.current.applicationContext
    val feedback by rememberUpdatedState(Locus.feedback)
    val resources by rememberUpdatedState(LocalResources.current)
    val own by rememberUpdatedState(voice.own)
    // One for the screen's life: voice mode and Read aloud keep it.
    val speech = remember {
        OwnSpeech({ asked, text -> ownVoiceSpeech(context).audio(asked, text) }, AndroidSpeechPlayer()) { problem ->
            ownVoiceFailedText(resources, problem) { ownVoiceSpeech(context).firstTimeGone(own) }?.let { feedback.show(it, Tone.Caution) }
        }
    }
    speech.settings = voice
    return speech
}
