package dev.locus.core.data.speech

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.locus.core.llm.SpeechException
import dev.locus.core.llm.SpeechProblem
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Plays one piece of speech. */
interface SpeechPlayer {
    /** Plays [audio] at [rate] and returns at its end; cancelling stops the sound at once. Throws [SpeechException] when it can't be played. */
    suspend fun play(audio: ByteArray, rate: Float)
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class SpeechPlayerModule {
    @Binds abstract fun player(impl: AndroidSpeechPlayer): SpeechPlayer
}

/** [MediaPlayer] over the bytes in memory, so no file is ever written. Called on the main thread, as MediaPlayer's callbacks need. */
class AndroidSpeechPlayer @Inject constructor() : SpeechPlayer {
    override suspend fun play(audio: ByteArray, rate: Float) {
        val player = MediaPlayer()
        try {
            suspendCancellableCoroutine { done ->
                val fail = { if (done.isActive) done.resumeWithException(SpeechException(SpeechProblem.NOT_AUDIO)) }
                player.setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                )
                player.setOnPreparedListener { p ->
                    // Not every device can change the speed of every format; normal speed is better than no voice.
                    runCatching { p.playbackParams = p.playbackParams.setSpeed(rate) }
                    p.start()
                }
                player.setOnCompletionListener { if (done.isActive) done.resume(Unit) }
                player.setOnErrorListener { _, _, _ -> fail(); true }
                // Runs where cancel() is called, not at the next dispatch: the sound ends there and then.
                done.invokeOnCancellation { player.release() }
                runCatching {
                    player.setDataSource(Bytes(audio))
                    player.prepareAsync()
                }.onFailure { fail() }
            }
        } finally {
            player.release()
        }
    }

    private class Bytes(private val audio: ByteArray) : MediaDataSource() {
        override fun getSize() = audio.size.toLong()

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= audio.size) return -1
            val n = minOf(size, audio.size - position.toInt())
            audio.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
            return n
        }

        override fun close() = Unit
    }
}
