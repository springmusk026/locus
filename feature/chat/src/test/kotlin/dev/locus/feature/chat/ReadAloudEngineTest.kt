package dev.locus.feature.chat

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTextToSpeech
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Read aloud when the speech engine's process has ended: the engine calls nobody, whether it still took the text or not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ReadAloudEngineTest.EndedEngine::class])
class ReadAloudEngineTest {
    @Implements(TextToSpeech::class)
    class EndedEngine : ShadowTextToSpeech() {
        @Implementation
        override fun speak(text: CharSequence?, queueMode: Int, params: Bundle?, utteranceId: String?): Int = answer.also { asked = true }

        companion object {
            var answer = TextToSpeech.ERROR
            var asked = false
        }
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val first = ReadingReply("chat", "r1")
    private val second = ReadingReply("chat", "r2")
    private val reports = mutableListOf<String>()
    private val readAloud = ReadAloud(context, scope) { reports += it }

    @After
    fun done() = scope.cancel()

    /** Reads a reply on an engine that answers [taken] to it. */
    private fun read(taken: Int, reply: String = "Hello there."): TextToSpeech {
        EndedEngine.answer = taken
        EndedEngine.asked = false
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
        readAloud.start(first, reply, VoiceSettings())
        waitUntil { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(engine).onInitListener.onInit(TextToSpeech.SUCCESS)
        waitUntil { EndedEngine.asked }
        return engine
    }

    private fun assertLetGo(engine: TextToSpeech) {
        assertEquals(listOf(context.getString(R.string.chat_readaloud_failed)), reports)
        assertNull(readAloud.reading)
        assertTrue(shadowOf(engine).isShutdown)
    }

    @Test
    fun `it says so and lets the engine go, so the next tap starts a new one`() = assertLetGo(read(TextToSpeech.ERROR))

    @Test
    fun `an engine that dies while it reads doesn't leave Reading there for ever`() {
        val engine = read(TextToSpeech.SUCCESS)
        assertEquals(first, readAloud.reading)
        shadowOf(engine).utteranceProgressListener.onStart("locus-1-0")
        // It has begun, so it doesn't get the 15 seconds of a voice that may still be loading.
        passes(6)
        assertLetGo(engine)
    }

    @Test
    fun `a finished piece of a long reply starts the wait again`() {
        val engine = read(TextToSpeech.SUCCESS, "Hello there. ".repeat(TextToSpeech.getMaxSpeechInputLength() / 10))
        val listener = shadowOf(engine).utteranceProgressListener
        listener.onStart("locus-1-0")
        passes(4)
        listener.onDone("locus-1-0")
        passes(3)
        assertEquals(first, readAloud.reading)
        passes(3)
        assertLetGo(engine)
    }

    @Test
    fun `a late error of one reply doesn't stop the next`() {
        val engine = read(TextToSpeech.SUCCESS)
        // Waits for the main thread, where the user starts the next reply first.
        shadowOf(engine).utteranceProgressListener.onError("locus-1-0", TextToSpeech.ERROR)
        EndedEngine.asked = false
        readAloud.start(second, "And hello again.", VoiceSettings())
        waitUntil { EndedEngine.asked }
        assertEquals(second, readAloud.reading)
        assertEquals(emptyList(), reports)
    }

    @Test
    fun `stopped by the user, nothing is reported`() {
        read(TextToSpeech.SUCCESS)
        readAloud.stop()
        passes(60)
        assertEquals(emptyList(), reports)
    }

    private fun passes(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)

    /** Part of the work is on another thread ([Dispatchers.Default]), which then posts to the main one. */
    private fun waitUntil(done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.onSpinWait()
        }
        assertTrue(done())
    }
}
