package dev.locus.feature.workspace.preview

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A file's sound beside others: a reply read aloud and music pause for it, and a call pauses it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FileSoundTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val audio = shadowOf(app.getSystemService(AudioManager::class.java))
    private var playing = false
    private val sound = FileSound(app, start = { playing = true }, pause = { playing = false })

    private fun focus(change: Int) = audio.lastAudioFocusRequest.listener.onAudioFocusChange(change)

    @Test
    fun `it takes the sound for the time it plays, and gives it back`() {
        sound.play()
        assertEquals(true, playing)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, audio.lastAudioFocusRequest.durationHint)
        assertNull(audio.lastAbandonedAudioFocusRequest)
        sound.stop()
        assertEquals(false, playing)
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
    }

    @Test
    fun `a call pauses it and it goes on after, but not once the user paused it`() {
        sound.play()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(false, playing)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(true, playing)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        sound.stop()
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(false, playing)
    }

    @Test
    fun `started during a call it waits, and other music or unplugged headphones pause it for good`() {
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        sound.play()
        assertEquals(false, playing)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(true, playing)
        focus(AudioManager.AUDIOFOCUS_LOSS)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(false, playing)

        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        sound.play()
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(false, playing)
    }

    @Test
    fun `a video takes the sound when it plays, not when it is opened`() {
        val video = SoundVideoView(app)
        video.setVideoPath("/a.mp4")
        assertNull(audio.lastAudioFocusRequest)
        video.start()
        assertNotNull(audio.lastAudioFocusRequest)
        assertNull(audio.lastAbandonedAudioFocusRequest)
        video.pause()
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
    }
}
