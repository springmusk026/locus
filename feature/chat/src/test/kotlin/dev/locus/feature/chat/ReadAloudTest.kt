package dev.locus.feature.chat

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.speech.SpeechPlayer
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.VoiceSettings
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTextToSpeech

/** The app's reader: pause, skip, the end, another reply, and who has the sound. The engine says only what a test makes it say. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ReadAloudTest.QuietEngine::class])
class ReadAloudTest {
    /** Keeps what it was given since it was last silenced, and says nothing by itself. */
    @Implements(TextToSpeech::class)
    class QuietEngine : ShadowTextToSpeech() {
        @Implementation
        override fun speak(text: CharSequence?, queueMode: Int, params: Bundle?, utteranceId: String?): Int {
            if (queueMode == TextToSpeech.QUEUE_FLUSH) queue.clear()
            queue += utteranceId!! to text.toString()
            return TextToSpeech.SUCCESS
        }

        @Implementation
        override fun stop(): Int = TextToSpeech.SUCCESS.also { queue.clear() }

        companion object {
            val queue = mutableListOf<Pair<String, String>>()
        }
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val audio = shadowOf(context.getSystemService(AudioManager::class.java))
    private val reports = mutableListOf<String>()
    private var playing = 0

    /** The piece the own voice says now; completing [heard] ends it. */
    private var sounding = ""
    private var heard = CompletableDeferred<Unit>()
    private val player = object : SpeechPlayer {
        override suspend fun play(audio: ByteArray, rate: Float) = try {
            playing++
            sounding = audio.decodeToString()
            heard = CompletableDeferred()
            heard.await()
        } finally {
            playing--
        }
    }

    /** What was sent to be spoken: to which voice, and how the piece begins. */
    private val asked = mutableListOf<Pair<String, String>>()
    private val own = OwnSpeech({ voice, text -> text.take(1).also { asked += voice.providerId to it }.encodeToByteArray() }, player) {}
    private val aloud = ReadAloud(context, scope, own) { reports += it }
    private val reply = ReadingReply("chat", "r1")
    private val ownVoice = VoiceSettings(own = OwnVoice(on = true, providerId = "s", model = "m"))

    private val said get() = QuietEngine.queue.map { it.second }
    private val listener get() = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).utteranceProgressListener

    @Before
    fun phone() {
        QuietEngine.queue.clear()
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
            ResolveInfo().apply {
                serviceInfo = ServiceInfo().apply {
                    packageName = "com.example.tts"
                    name = "Engine"
                    applicationInfo = ApplicationInfo().apply { packageName = "com.example.tts" }
                }
            },
        )
        ShadowTextToSpeech.addLanguageAvailability(Locale.US)
    }

    @After
    fun done() {
        aloud.stop()
        scope.cancel()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitUntil(done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done() && System.nanoTime() < end) {
            idle()
            Thread.onSpinWait()
        }
        assertTrue(done())
    }

    /** Reads [text] with the phone's voice, up to the engine having all of it. */
    private fun read(text: String = TEXT, of: ReadingReply = reply) {
        aloud.start(of, text, VoiceSettings())
        waitUntil { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
        waitUntil { QuietEngine.queue.isNotEmpty() }
    }

    /** The engine begins the [n]th piece of what it has, and is at character [at] of it. */
    private fun says(n: Int, at: Int? = null) {
        val id = QuietEngine.queue[n].first
        listener.onStart(id)
        at?.let { listener.onRangeStart(id, it, it + 1, 0) }
        idle()
    }

    private fun focus(change: Int) {
        audio.lastAudioFocusRequest.listener.onAudioFocusChange(change)
        idle()
    }

    @Test
    fun `pause silences the engine, and it goes on from the sentence it was in`() {
        read()
        says(1, at = 12)
        aloud.pause()
        assertEquals(emptyList(), said)
        assertTrue(aloud.paused)
        assertEquals(reply, aloud.reading)
        // Whoever played before may go on.
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
        aloud.resume()
        waitUntil { said.isNotEmpty() }
        assertEquals(listOf("Fourth one.", "The end."), said)
        assertFalse(aloud.paused)
    }

    @Test
    fun `an engine that doesn't say where it is goes on from the paragraph`() {
        read()
        says(1)
        aloud.pause()
        aloud.resume()
        waitUntil { said.isNotEmpty() }
        assertEquals(listOf("Third one. Fourth one.", "The end."), said)
    }

    @Test
    fun `back and forward go by paragraph, and stop at both ends`() {
        read()
        says(0)
        assertNull(aloud.place.back)
        aloud.skipTo(aloud.place.forward!!)
        waitUntil { said.isNotEmpty() }
        assertEquals("Third one. Fourth one.", said.first())
        aloud.skipTo(aloud.place.forward!!)
        waitUntil { said.isNotEmpty() }
        assertEquals(listOf("The end."), said)
        assertNull(aloud.place.forward)
        aloud.skipTo(aloud.place.back!!)
        waitUntil { said.isNotEmpty() }
        assertEquals(listOf("Third one. Fourth one.", "The end."), said)
        assertEquals(reply, aloud.reading)
    }

    @Test
    fun `a skip while paused stays paused, and goes on from there`() {
        read()
        aloud.pause()
        aloud.skipTo(aloud.place.forward!!)
        idle()
        assertTrue(aloud.paused)
        assertEquals(emptyList(), said)
        aloud.resume()
        waitUntil { said.isNotEmpty() }
        assertEquals("Third one. Fourth one.", said.first())
    }

    @Test
    fun `the end of the last piece ends it, gives the sound back and lets the engine go`() {
        read()
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        val ids = QuietEngine.queue.map { it.first }
        ids.forEach { id ->
            assertEquals(reply, aloud.reading)
            listener.onStart(id)
            listener.onDone(id)
            idle()
        }
        assertNull(aloud.reading)
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
        assertTrue(shadowOf(engine).isShutdown)
        assertEquals(emptyList(), reports)
    }

    @Test
    fun `another reply takes its place, from its own start`() {
        read()
        says(1, at = 12)
        val late = QuietEngine.queue.last().first
        val other = ReadingReply("other chat", "r9")
        aloud.pause()
        aloud.start(other, "Something else.", VoiceSettings())
        waitUntil { said.isNotEmpty() }
        assertEquals(listOf("Something else."), said)
        assertEquals(other, aloud.reading)
        assertFalse(aloud.paused)
        // The first one's end, late, isn't this one's.
        listener.onDone(late)
        idle()
        assertEquals(other, aloud.reading)
    }

    @Test
    fun `it holds the sound, pauses for a call and goes on after it`() {
        read()
        assertNotNull(audio.lastAudioFocusRequest)
        says(1, at = 12)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(aloud.paused)
        assertEquals(emptyList(), said)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        waitUntil { said.isNotEmpty() }
        assertEquals("Fourth one.", said.first())
        assertFalse(aloud.paused)
    }

    @Test
    fun `music that starts pauses it until the user goes on`() {
        read()
        focus(AudioManager.AUDIOFOCUS_LOSS)
        assertTrue(aloud.paused)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(aloud.paused)
        assertEquals(emptyList(), said)
        aloud.resume()
        waitUntil { said.isNotEmpty() }
    }

    @Test
    fun `the user's pause isn't ended by the sound coming free`() {
        read()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        aloud.pause()
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(aloud.paused)
    }

    @Test
    fun `started during a call, it waits for its end`() {
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        aloud.start(reply, TEXT, VoiceSettings())
        idle()
        assertTrue(aloud.paused)
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance())
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(aloud.paused)
        waitUntil { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
    }

    @Test
    fun `off screen the phone's voice goes on`() {
        read()
        aloud.onScreen = false
        assertEquals(reply, aloud.reading)
        assertEquals(3, said.size)
    }

    @Test
    fun `off screen the own voice stops, also one that waits for a call to end`() {
        aloud.start(reply, TEXT, ownVoice)
        waitUntil { playing == 1 }
        aloud.onScreen = false
        assertNull(aloud.reading)
        waitUntil { playing == 0 }
        aloud.onScreen = true

        aloud.start(reply, TEXT, ownVoice)
        waitUntil { playing == 1 }
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        aloud.onScreen = false
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertNull(aloud.reading)
        waitUntil { playing == 0 }
        aloud.onScreen = true

        // Paused by the user it makes no sound: it is there when they come back.
        aloud.start(reply, TEXT, ownVoice)
        waitUntil { playing == 1 }
        aloud.pause()
        aloud.onScreen = false
        assertEquals(reply, aloud.reading)
        waitUntil { playing == 0 }
    }

    @Test
    fun `a new speed says the sentence again with it`() {
        read()
        says(1, at = 12)
        aloud.follow(VoiceSettings(speechRate = 1.5f))
        waitUntil { said.isNotEmpty() }
        assertEquals(listOf("Fourth one.", "The end."), said)
        assertFalse(aloud.paused)
    }

    /** The own voice reads [LONG], one paragraph to a piece, up to "B" playing with "C" fetched ahead. */
    private fun ownReadsB() {
        aloud.start(reply, LONG, ownVoice)
        waitUntil { sounding == "A" && asked.size == 2 }
        heard.complete(Unit)
        waitUntil { sounding == "B" && asked.size == 3 }
        assertEquals(listOf("s" to "A", "s" to "B", "s" to "C"), asked)
    }

    /** Lets [ms] go by. */
    private fun after(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Test
    fun `the own voice switched off gets nothing more, and the phone's reads on from the sentence`() {
        ownReadsB()
        aloud.follow(VoiceSettings())
        waitUntil { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        assertEquals(0, playing)
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
        waitUntil { said.isNotEmpty() }
        assertEquals(listOf("B", "C", "D"), said.map { it.take(1) })
        after(10_000)
        assertEquals(3, asked.size)
        assertFalse(aloud.paused)
    }

    @Test
    fun `another own voice reads on from the sentence, once its name is typed, and the old one gets nothing more`() {
        ownReadsB()
        aloud.follow(ownVoice.copy(own = ownVoice.own.copy(providerId = "t", model = "n")))
        idle()
        assertEquals(0, playing)
        after(1_000)
        aloud.follow(ownVoice.copy(own = ownVoice.own.copy(providerId = "t", model = "new")))
        after(1_000)
        assertEquals(3, asked.size)
        after(1_000)
        waitUntil { playing == 1 && asked.size == 5 }
        assertEquals("B", sounding)
        assertEquals(listOf("t" to "B", "t" to "C"), asked.drop(3))
    }

    @Test
    fun `switched off while paused, the phone's voice goes on`() {
        ownReadsB()
        aloud.pause()
        aloud.follow(VoiceSettings())
        after(10_000)
        assertTrue(aloud.paused)
        aloud.resume()
        waitUntil { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        assertEquals(3, asked.size)
    }

    @Test
    fun `the own voice goes on from its piece, and asks for nothing it still has`() {
        ownReadsB()
        aloud.pause()
        waitUntil { playing == 0 }
        aloud.resume()
        waitUntil { playing == 1 }
        assertEquals("B", sounding)
        // Back is to the paragraph before: its clip is still here too, and needs no wait.
        aloud.skipTo(aloud.place.back!!)
        waitUntil { playing == 1 && sounding == "A" }
        assertEquals(3, asked.size)
    }

    @Test
    fun `skips in a row ask the own voice only for where they end`() {
        ownReadsB()
        aloud.stop()
        asked.clear()
        aloud.start(reply, LONG, ownVoice)
        waitUntil { playing == 1 && asked.size == 2 }
        aloud.skipTo(aloud.place.forward!!)
        aloud.skipTo(aloud.place.forward!!)
        aloud.skipTo(aloud.place.forward!!)
        after(200)
        assertEquals(2, asked.size)
        after(200)
        waitUntil { playing == 1 && sounding == "D" }
        assertEquals(listOf("s" to "D"), asked.drop(2))
        assertNull(aloud.place.forward)
    }

    @Test
    fun `unplugged headphones pause it until the user goes on`() {
        read()
        val noisy = Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        context.sendBroadcast(noisy)
        idle()
        assertTrue(aloud.paused)
        assertEquals(emptyList(), said)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(aloud.paused)
        assertFalse(shadowOf(context as Application).hasReceiverForIntent(noisy), "paused, it no longer listens for it")
    }

    private companion object {
        /** Four paragraphs of 150 characters, beginning with A to D: a piece of the own voice's each. */
        val LONG = "ABCD".map { it + "bcd ".repeat(36) + "ends." }.joinToString("\n\n")
        const val TEXT = "First one. Second one.\n\nThird one. Fourth one.\n\nThe end."
    }

    @Test
    fun `read from a place, it begins there`() {
        aloud.start(reply, TEXT, VoiceSettings(), ReadFrom(TEXT.substringBefore("Third"), "fourth one"))
        waitUntil { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.SUCCESS)
        waitUntil { said.isNotEmpty() }
        assertEquals(listOf("Fourth one.", "The end."), said)
    }

    @Test
    fun `paused off screen it keeps the sound, goes on from there, and gives it back when Locus is open again`() {
        read()
        aloud.onScreen = false
        aloud.pause()
        aloud.pause()
        assertTrue(aloud.paused)
        assertNull(audio.lastAbandonedAudioFocusRequest)
        val before = audio.lastAudioFocusRequest
        aloud.resume()
        waitUntil { said.isNotEmpty() }
        assertSame(before, audio.lastAudioFocusRequest)
        aloud.pause()
        aloud.onScreen = true
        assertTrue(aloud.paused)
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
    }

    @Test
    fun `paused off screen, a call's end doesn't start it`() {
        read()
        aloud.onScreen = false
        aloud.pause()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(aloud.paused)
        assertEquals(emptyList(), said)
        // The sound came back with the call's end, for the lock screen's play, and is given back in Locus.
        assertNull(audio.lastAbandonedAudioFocusRequest)
        aloud.onScreen = true
        assertTrue(aloud.paused)
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
    }

    @Test
    fun `opened during a call, a reply paused off screen gives the sound back too`() {
        read()
        aloud.onScreen = false
        aloud.pause()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        aloud.onScreen = true
        assertTrue(aloud.paused)
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
    }

    @Test
    fun `play on the lock screen during a call waits for its end`() {
        read()
        aloud.onScreen = false
        aloud.pause()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        val before = audio.lastAudioFocusRequest
        aloud.resume()
        aloud.resume()
        idle()
        assertTrue(aloud.paused)
        assertEquals(emptyList(), said)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        waitUntil { said.isNotEmpty() }
        assertFalse(aloud.paused)
        assertSame(before, audio.lastAudioFocusRequest)
    }

    @Test
    fun `gone on with off screen, the own voice's reply has the phone's voice and nothing more is asked for`() {
        ownReadsB()
        aloud.pause()
        aloud.onScreen = false
        aloud.resume()
        waitUntil { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        assertEquals(0, playing)
        assertEquals(3, asked.size)
        assertEquals(reply, aloud.reading)
    }
}
