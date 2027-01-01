package dev.locus.feature.chat

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.model.VoiceSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The reader's buttons outside Locus: what they offer, what they do, and that they give nothing of the reply away. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ReadAloudTest.QuietEngine::class])
class ReadAloudControlsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var guarded = false
    private val aloud = ReadAloud(context, scope) {}
    private val controls = ReadAloudControls(context, aloud) { guarded }
    private val shown: Notification?
        get() = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(ReadAloudControls.NOTIFICATION)

    @After
    fun done() {
        aloud.stop()
        controls.show(null)
        scope.cancel()
    }

    private fun read() {
        aloud.start(ReadingReply("chat", "r1"), "Secret plan.\n\nSecond.\n\nThird.", VoiceSettings())
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (aloud.place.text == null && System.nanoTime() < end) idle()
        controls.show(aloud.player(guarded))
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun press(label: Int) {
        val button = assertNotNull(shown).actions.single { it.title == context.getString(label) }
        button.actionIntent.send()
        idle()
        controls.show(aloud.player(guarded))
    }

    @Test
    fun `its buttons pause, skip and go on`() {
        read()
        assertEquals(listOf("Pause reading", "Forward one paragraph"), assertNotNull(shown).actions.map { it.title })
        press(R.string.chat_readaloud_pause)
        assertTrue(aloud.paused)
        press(R.string.chat_readaloud_forward)
        assertEquals(1, aloud.place.sentence)
        assertEquals(listOf("Back one paragraph", "Go on reading", "Forward one paragraph"), assertNotNull(shown).actions.map { it.title })
        press(R.string.chat_readaloud_resume)
        assertFalse(aloud.paused)
    }

    @Test
    fun `it shows on a locked phone and doesn't say what is read`() {
        read()
        val notification = assertNotNull(shown)
        assertEquals(Notification.VISIBILITY_PUBLIC, notification.visibility)
        assertEquals("Locus is reading", notification.extras.getString(Notification.EXTRA_TITLE))
        assertNull(notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertNotNull(notification.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java))
    }

    @Test
    fun `swiped away it stops, and the end takes it away`() {
        read()
        assertNotNull(shown).deleteIntent.send()
        idle()
        assertNull(aloud.reading)
        controls.show(aloud.player(guarded))
        assertNull(shown)
        // Nothing listens any more, and it can come back.
        read()
        assertNotNull(shown)
    }

    @Test
    fun `with Lock Locus on, a reply paused off screen goes on only from Locus`() {
        guarded = true
        read()
        val play = assertNotNull(shown).let { aloud.pause(); controls.show(aloud.player(guarded)); assertNotNull(shown).actions.single { it.title == "Go on reading" } }
        aloud.resume()
        aloud.onScreen = false
        controls.show(aloud.player(guarded))
        press(R.string.chat_readaloud_pause)
        assertTrue(assertNotNull(shown).actions.isNullOrEmpty())
        play.actionIntent.send()
        idle()
        assertTrue(aloud.paused)
        aloud.onScreen = true
        aloud.resume()
        assertFalse(aloud.paused)
    }

    @Test
    fun `a headset is offered only what the reader can do`() {
        fun can(player: ReadAloudPlayer, action: Long) = player.actions and action != 0L
        val first = ReadAloudPlayer(paused = false, back = false, forward = true)
        assertTrue(can(first, PlaybackState.ACTION_PAUSE) && can(first, PlaybackState.ACTION_SKIP_TO_NEXT) && can(first, PlaybackState.ACTION_PLAY_PAUSE))
        assertFalse(can(first, PlaybackState.ACTION_PLAY) || can(first, PlaybackState.ACTION_SKIP_TO_PREVIOUS))
        val last = ReadAloudPlayer(paused = true, back = true, forward = false)
        assertTrue(can(last, PlaybackState.ACTION_PLAY) && can(last, PlaybackState.ACTION_SKIP_TO_PREVIOUS))
        assertEquals(PlaybackState.ACTION_STOP, last.copy(locked = true).actions)
        assertFalse(can(last, PlaybackState.ACTION_PAUSE) || can(last, PlaybackState.ACTION_SKIP_TO_NEXT))
    }
}
