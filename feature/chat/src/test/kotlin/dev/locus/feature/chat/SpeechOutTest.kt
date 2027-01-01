package dev.locus.feature.chat

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.speech.SpeechPlayer
import dev.locus.core.llm.SpeechException
import dev.locus.core.llm.SpeechProblem
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.voice.SystemMouth
import dev.locus.feature.chat.voice.VoiceWords
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What reaches the system's voice (docs/design/voice-mode.md, "What is never said"): voice mode's [SystemMouth] and Read
 * aloud ([ReadAloud]) hand the engine cleaned text only, also when the text is long enough to be cut into chunks and a
 * credential's name ends one chunk while its value would start the next.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SpeechOutTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun installEngine() {
        // An engine on the phone, so both take the engine as working.
        val engine = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = "com.example.tts"
                name = "Engine"
                applicationInfo = ApplicationInfo().apply { packageName = "com.example.tts" }
            }
        }
        shadowOf(context.packageManager).addResolveInfoForIntent(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), engine)
        ShadowTextToSpeech.addLanguageAvailability(Locale.US)
    }

    /**
     * One sentence too long for one chunk, cut between words: the first chunk ends exactly with [head], the next would
     * start with [value]. The engine takes [TextToSpeech.getMaxSpeechInputLength] characters; voice mode cuts one short.
     */
    private fun acrossBoundary(head: String, value: String, max: Int): String = "x".repeat(max - head.length - 1) + " $head $value and that's all."

    private fun spoken(tts: TextToSpeech): List<String> = shadowOf(tts).spokenTextList

    private fun assertClean(said: List<String>, vararg secrets: String) {
        assertTrue(said.size >= 2, "one chunk only: the text wasn't long enough to test the cut")
        for (secret in secrets) assertFalse(said.any { secret in it }, "\"$secret\" reached the engine: ${said.map { it.takeLast(60) }}")
        assertTrue(said.any { "a secret" in it }, "nothing said as a secret")
    }

    @Test
    fun `voice mode's voice gets only cleaned text, a password cut from its name by a chunk included`() {
        val mouth = SystemMouth(context, VoiceWords(), null) { null }
        val max = TextToSpeech.getMaxSpeechInputLength() - 1
        val text = acrossBoundary("the password is", "hunter2", max) + " Also postgresql://admin:Tr0ub4dor9@db.internal/prod."
        mouth.speak(text, 1)
        val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(tts).onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        mouth.speak(text, 2)
        assertClean(spoken(tts), "hunter2", "Tr0ub4dor9", "admin:")
        mouth.shutdown()
    }

    @Test
    fun `read aloud gets only cleaned text, a bearer token cut from its scheme by a chunk included`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val readAloud = ReadAloud(context, scope) { error(it) }
        val max = TextToSpeech.getMaxSpeechInputLength() - 1
        // ReadAloud ends a line with a full stop, so the head is counted without it.
        val markdown = acrossBoundary("the header is Authorization: Bearer", "abcdefgh12345678", max) + "\n\nThe password is `hunter2`."
        readAloud.start(ReadingReply("c", "r1"), markdown, VoiceSettings())
        waitFor { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(tts).onInitListener.onInit(TextToSpeech.SUCCESS)
        // Read aloud prepares the reply in its own coroutine and queues all of it at once.
        waitFor { spoken(tts).isNotEmpty() }
        assertClean(spoken(tts), "abcdefgh12345678", "hunter2")
        readAloud.stop()
        scope.cancel()
    }

    /** The own voice ([OwnSpeech]) in Read aloud: a call takes the sound away, and what it couldn't say the system's voice does. */
    @Test
    fun `read aloud with the own voice falls silent when audio focus is lost, and hands a failure to the system's voice`() {
        // The main thread, as on the screen.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var silenced = false
        var fails = false
        var playing = false
        val player = object : SpeechPlayer {
            override suspend fun play(audio: ByteArray, rate: Float) = try { playing = true; awaitCancellation() } finally { silenced = true }
        }
        val own = OwnSpeech({ _, _ ->
            if (fails) throw SpeechException(SpeechProblem.NETWORK)
            ByteArray(0)
        }, player) {}
        val voice = VoiceSettings(own = OwnVoice(on = true, providerId = "s", model = "m"))
        val readAloud = ReadAloud(context, scope, own) { error(it) }
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))

        readAloud.start(ReadingReply("c", "r1"), "Hello there.", voice)
        waitFor { playing }
        assertEquals(ReadingReply("c", "r1"), readAloud.reading)
        audio.lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(readAloud.paused)
        waitFor { silenced }

        readAloud.start(ReadingReply("c", "r2"), "Hello there.", voice)
        // At once: also while its text is still being prepared.
        readAloud.onScreen = false
        assertNull(readAloud.reading)
        readAloud.onScreen = true

        fails = true
        readAloud.start(ReadingReply("c", "r3"), "The password is `hunter2`. Bye.", voice)
        waitFor { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(tts).onInitListener.onInit(TextToSpeech.SUCCESS)
        waitFor { spoken(tts).isNotEmpty() }
        assertEquals(listOf("The password is a secret. Bye."), spoken(tts))
        readAloud.stop()
        scope.cancel()
    }

    private fun waitFor(done: () -> Boolean) = runBlocking {
        withTimeout(WAIT_MS) { while (!done()) { shadowOf(Looper.getMainLooper()).idle(); delay(POLL_MS) } }
    }

    private companion object {
        const val POLL_MS = 5L
        const val WAIT_MS = 30_000L
    }
}
