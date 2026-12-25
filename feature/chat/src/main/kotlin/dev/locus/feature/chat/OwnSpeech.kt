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
                gaveUp = false
                told = false
            }
            field = value
        }

    /** It failed in a way that asking again won't mend (a refused key, no credit, no audio): the phone's voice from now on. */
    private var gaveUp = false
    private var told = false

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

    /** How many of [pieces] were said. */
    private suspend fun sayPieces(pieces: List<String>): Int = coroutineScope {
        var next: Deferred<Clip>? = pieces.firstOrNull()?.let { fetching(it) }
        var said = 0
        while (next != null) {
            val clip = next.await()
            next = if (clip.failed == null) pieces.getOrNull(said + 1)?.let { fetching(it) } else null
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

    private fun CoroutineScope.fetching(piece: String): Deferred<Clip> = async {
        try {
            Clip(fetch(settings.own, piece))
        } catch (e: SpeechException) {
            Clip(ByteArray(0), e.problem)
        }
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
