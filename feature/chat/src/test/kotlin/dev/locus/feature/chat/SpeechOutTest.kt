package dev.locus.feature.chat

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import dev.locus.feature.chat.voice.SystemMouth
import dev.locus.feature.chat.voice.VoiceWords
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import kotlin.test.assertFalse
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
        val reading = SupervisorJob()
        val scope = CoroutineScope(reading + Dispatchers.Unconfined)
        val readAloud = ReadAloud(context, scope) { error(it) }
        val max = TextToSpeech.getMaxSpeechInputLength() - 1
        // ReadAloud ends a line with a full stop, so the head is counted without it.
        val markdown = acrossBoundary("the header is Authorization: Bearer", "abcdefgh12345678", max) + "\n\nThe password is `hunter2`."
        readAloud.start("r1", markdown)
        val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(tts).onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        // Read aloud prepares and queues the reply in its own coroutine: once that ends, all of it is queued.
        runBlocking { withTimeout(WAIT_MS) { reading.children.forEach { it.join() } } }
        assertClean(spoken(tts), "abcdefgh12345678", "hunter2")
        readAloud.shutdown()
        scope.cancel()
    }

    private companion object {
        const val WAIT_MS = 30_000L
    }
}
