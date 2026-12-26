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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

/** Read aloud when the speech engine's process has ended: the engine takes nothing and calls nobody. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ReadAloudEngineTest.EndedEngine::class])
class ReadAloudEngineTest {
    @Implements(TextToSpeech::class)
    class EndedEngine : ShadowTextToSpeech() {
        @Implementation
        override fun speak(text: CharSequence?, queueMode: Int, params: Bundle?, utteranceId: String?): Int = TextToSpeech.ERROR
    }

    @Test
    fun `it says so and lets the engine go, so the next tap starts a new one`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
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
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val reports = mutableListOf<String>()
        val readAloud = ReadAloud(context, scope) { reports += it }
        readAloud.start("r1", "Hello there.")
        waitUntil { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(engine).onInitListener.onInit(TextToSpeech.SUCCESS)
        waitUntil { reports.isNotEmpty() }
        assertEquals(listOf(context.getString(R.string.chat_readaloud_failed)), reports)
        assertNull(readAloud.reading)
        assertTrue(shadowOf(engine).isShutdown)
        scope.cancel()
    }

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
