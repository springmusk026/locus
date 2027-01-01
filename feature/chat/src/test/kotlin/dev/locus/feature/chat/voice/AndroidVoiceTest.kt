package dev.locus.feature.chat.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.model.VoiceSettings
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowTextToSpeech

/** Voice mode's Android side against Robolectric's recognizer, voice and audio focus, with the real [VoiceSession]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidVoiceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val words = VoiceWords()
    private var holder: VoiceSession? = null
    private val ears = SystemEars(context, words) { holder }
    private val mouth = SystemMouth(context, words, null) { holder }

    private object NoAgent : VoiceAgent {
        override fun send(text: String) = Unit
        override fun answer(callId: String, approved: Boolean) = Unit
    }

    private fun session(settings: VoiceSettings = VoiceSettings()) = VoiceSession(ears, mouth, NoAgent, { 0L }, settings, words).also { holder = it }

    private val recognizer get() = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    private val asked: String? get() = recognizer.lastRecognizerIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun fail(error: Int) {
        recognizer.triggerOnError(error)
        idle()
    }

    @Before
    fun aRecognizer() {
        SilentEngine.speaking = false
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        val service = ComponentName(context, "Recognizer")
        shadowOf(context.packageManager).run {
            addServiceIfNotPresent(service)
            addIntentFilterForService(service, IntentFilter(RecognitionService.SERVICE_INTERFACE))
        }
    }

    @After
    fun done() {
        ears.destroy()
        mouth.shutdown()
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
    }

    private fun anEngine() = shadowOf(context.packageManager).addResolveInfoForIntent(
        Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
        ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = "com.example.tts"
                name = "Engine"
                applicationInfo = ApplicationInfo().apply { packageName = "com.example.tts" }
            }
        },
    )

    private fun engineAnswers(status: Int) {
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(status)
        idle()
    }

    // ---- the language it listens in

    @Test
    fun `no language is asked for unless Settings says so`() {
        ears.listen()
        idle()
        assertFalse(recognizer.lastRecognizerIntent.hasExtra(RecognizerIntent.EXTRA_LANGUAGE))
        ears.cancel()
        ears.language = "es-ES"
        ears.listen()
        idle()
        assertEquals("es-ES", asked)
    }

    @Test
    fun `a language the phone doesn't have leaves voice mode listening in the recognizer's own`() {
        ears.language = "es-ES"
        val s = session()
        s.start()
        idle()
        assertEquals("es-ES", asked)
        assertTrue(ears.engine.value.onDevice)
        fail(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
        assertFalse(ears.engine.value.onDevice)
        assertEquals("es-ES", asked)
        fail(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
        assertEquals("es-ES", asked)
        fail(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
        // As if no language had been asked for, and the screen says why.
        assertEquals(null, asked)
        assertTrue(ears.engine.value.onDevice)
        assertTrue(ears.engine.value.note.endsWith(words.otherLanguageNote))
        assertIs<VoicePhase.Listening>(s.phase.value)
        recognizer.triggerOnReadyForSpeech(Bundle())
        recognizer.triggerOnPartialResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("hello")) })
        idle()
        assertEquals("hello", assertIs<VoicePhase.Listening>(s.phase.value).partial)
    }

    @Test
    fun `with only an on-device recognizer a language it doesn't have is left out next`() {
        shadowOf(context.packageManager).removeService(ComponentName(context, "Recognizer"))
        assertFalse(SpeechRecognizer.isRecognitionAvailable(context))
        ears.language = "es-ES"
        val s = session()
        s.start()
        idle()
        assertEquals("es-ES", asked)
        fail(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
        assertEquals(null, asked)
        assertIs<VoicePhase.Listening>(s.phase.value)
        assertTrue(ears.engine.value.onDevice)
    }

    @Test
    fun `its own voice written in the other Chinese script isn't the user`() {
        assertFalse(BargeIn.interruptsUnspaced("這個問題現在已經解決了", "这个问题现在已经解决了"))
        assertFalse(BargeIn.interruptsUnspaced("这个问题现在已经解决了", "這個問題現在已經解決了"))
        assertTrue(BargeIn.interruptsUnspaced("請問明天天氣怎麼樣", "这个问题现在已经解决了"))
    }

    // ---- a voice that failed to start, or stopped working

    /** An engine whose process has ended while [dead]: it takes nothing and calls nobody. */
    @Implements(TextToSpeech::class)
    class EndingEngine : ShadowTextToSpeech() {
        @Implementation
        override fun speak(text: CharSequence?, queueMode: Int, params: Bundle?, utteranceId: String?): Int =
            if (dead) TextToSpeech.ERROR else super.speak(text, queueMode, params, utteranceId)

        companion object {
            var dead = false
        }
    }

    @Test
    @Config(shadows = [EndingEngine::class])
    fun `an engine whose process ended is replaced once, and the text said again`() {
        EndingEngine.dead = false
        anEngine()
        val s = session(VoiceSettings(interruptByVoice = false))
        s.onAgent(VoiceAgentView(questionId = "q1", question = "Which one?"))
        s.start()
        engineAnswers(TextToSpeech.SUCCESS)
        val first = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertEquals("Which one?", shadowOf(first).lastSpokenText)

        EndingEngine.dead = true
        s.needsScreen("")
        s.onAgent(VoiceAgentView(questionId = "q2", question = "And now?"))
        s.tap()
        val second = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotSame(first, second)
        assertIs<VoicePhase.Speaking>(s.phase.value)
        EndingEngine.dead = false
        engineAnswers(TextToSpeech.SUCCESS)
        assertEquals("And now?", shadowOf(second).lastSpokenText)

        // The new one doesn't take it either: said on screen, not silence.
        EndingEngine.dead = true
        s.needsScreen("")
        s.onAgent(VoiceAgentView(questionId = "q3", question = "Still there?"))
        s.tap()
        engineAnswers(TextToSpeech.SUCCESS)
        assertEquals(VoicePhase.Failed(words.couldNotSpeak), s.phase.value)
    }

    /** An engine that takes every text and then calls nobody, as one whose process dies in the middle of a sentence. */
    @Implements(TextToSpeech::class)
    class SilentEngine : ShadowTextToSpeech() {
        val texts = mutableListOf<String>()

        @Implementation
        override fun speak(text: CharSequence?, queueMode: Int, params: Bundle?, utteranceId: String?): Int {
            texts += text.toString()
            return TextToSpeech.SUCCESS
        }

        @Implementation
        fun isSpeaking(): Boolean = speaking

        companion object {
            var speaking = false
        }
    }

    private fun silent(engine: TextToSpeech) = shadowOf(engine) as SilentEngine

    private fun passes(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)

    /** Voice mode saying "Which one?" on an engine that began and is still speaking. */
    private fun speaking(): VoiceSession {
        anEngine()
        val s = session(VoiceSettings(interruptByVoice = false))
        s.onAgent(VoiceAgentView(questionId = "q1", question = "Which one?"))
        s.start()
        engineAnswers(TextToSpeech.SUCCESS)
        SilentEngine.speaking = true
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).utteranceProgressListener.onStart("voice-1-0")
        passes(60)
        assertIs<VoicePhase.Speaking>(s.phase.value)
        return s
    }

    @Test
    @Config(shadows = [SilentEngine::class])
    fun `an engine that dies in the middle of a sentence is replaced once, and its late word ends nothing`() {
        val s = speaking()
        val first = ShadowTextToSpeech.getLastTextToSpeechInstance()
        val old = shadowOf(first).utteranceProgressListener
        SilentEngine.speaking = false
        passes(6)
        val second = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotSame(first, second)
        assertTrue(shadowOf(first).isShutdown)
        engineAnswers(TextToSpeech.SUCCESS)
        assertEquals(listOf("Which one?"), silent(second).texts)

        // The same utterance id, from the engine that was let go.
        old.onDone("voice-1-0")
        old.onError("voice-1-0", TextToSpeech.ERROR)
        idle()
        assertIs<VoicePhase.Speaking>(s.phase.value)

        // The new one dies too: said on screen, and no third engine.
        passes(20)
        assertEquals(VoicePhase.Failed(words.couldNotSpeak), s.phase.value)
        assertSame(second, ShadowTextToSpeech.getLastTextToSpeechInstance())
    }

    @Test
    @Config(shadows = [SilentEngine::class])
    fun `the engine that took over ends the sentence as usual`() {
        val s = speaking()
        SilentEngine.speaking = false
        passes(6)
        engineAnswers(TextToSpeech.SUCCESS)
        val second = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(second).utteranceProgressListener.run {
            onStart("voice-1-0")
            onDone("voice-1-0")
        }
        idle()
        assertIs<VoicePhase.Listening>(s.phase.value)
        passes(60)
        assertSame(second, ShadowTextToSpeech.getLastTextToSpeechInstance())
        assertFalse(shadowOf(second).isShutdown)
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    @Test
    @Config(shadows = [SilentEngine::class])
    fun `a sentence that ended isn't said again`() {
        val s = speaking()
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        SilentEngine.speaking = false
        shadowOf(engine).utteranceProgressListener.onDone("voice-1-0")
        assertKept(engine)
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    @Test
    @Config(shadows = [SilentEngine::class])
    fun `a sentence that failed isn't said again`() {
        val s = speaking()
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        SilentEngine.speaking = false
        shadowOf(engine).utteranceProgressListener.onError("voice-1-0", TextToSpeech.ERROR)
        assertKept(engine)
        assertEquals(VoicePhase.Failed(words.couldNotSpeak), s.phase.value)
    }

    /** A minute later [engine] is still the one in use, with nothing more to say. */
    private fun assertKept(engine: TextToSpeech) {
        passes(60)
        assertSame(engine, ShadowTextToSpeech.getLastTextToSpeechInstance())
        assertFalse(shadowOf(engine).isShutdown)
        assertEquals(listOf("Which one?"), silent(engine).texts)
    }

    @Test
    @Config(shadows = [SilentEngine::class])
    fun `a voice paused by a call isn't a dead engine`() {
        val s = speaking()
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        SilentEngine.speaking = false
        s.focusLost(transient = true)
        passes(120)
        assertEquals(VoicePhase.Paused(words.pausedTransient), s.phase.value)
        assertSame(engine, ShadowTextToSpeech.getLastTextToSpeechInstance())
    }

    @Test
    fun `a speech engine that failed to start is made again for the next text`() {
        val s = session(VoiceSettings(interruptByVoice = false))
        s.onAgent(VoiceAgentView(questionId = "q1", question = "Which one?"))
        s.start()
        val first = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertIs<VoicePhase.Speaking>(s.phase.value)
        engineAnswers(TextToSpeech.ERROR)
        assertEquals(VoicePhase.Failed(words.noEngine, VoiceFix.TTS_SETTINGS), s.phase.value)

        // An engine is installed; the next thing to say is said.
        anEngine()
        s.onAgent(VoiceAgentView(questionId = "q3", question = "And now?"))
        s.tap()
        val second = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotSame(first, second)
        assertTrue(shadowOf(first).isShutdown)
        engineAnswers(TextToSpeech.SUCCESS)
        assertEquals("And now?", shadowOf(second).lastSpokenText)
    }

    @Test
    fun `an engine that answers after voice mode closed says nothing`() {
        anEngine()
        mouth.speak("Hello", 1)
        val late = ShadowTextToSpeech.getLastTextToSpeechInstance()
        mouth.shutdown()
        engineAnswers(TextToSpeech.SUCCESS)
        mouth.speak("Again", 2)
        assertNotSame(late, ShadowTextToSpeech.getLastTextToSpeechInstance())
        assertEquals(null, shadowOf(late).lastSpokenText)
    }

    // ---- audio focus held by a call

    @Test
    fun `opened during a call voice mode waits for its end`() {
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        val s = session()
        val focus = voiceModeFocus(context) { holder }
        s.start()
        assertIs<VoicePhase.Listening>(s.phase.value)
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        focus.request()
        assertEquals(VoicePhase.Paused(words.pausedTransient), s.phase.value)
        // The call ends: Android grants the focus asked for.
        s.focusGained()
        assertIs<VoicePhase.Listening>(s.phase.value)
        focus.abandon()
    }

    // ---- the app that listens

    private fun installed(packageName: String): String {
        val service = ComponentName(packageName, "$packageName.Listener")
        shadowOf(context.packageManager).run {
            addOrUpdateService(
                ServiceInfo().apply {
                    this.packageName = packageName
                    name = service.className
                    exported = true
                    applicationInfo = ApplicationInfo().apply { this.packageName = packageName }
                },
            )
            addIntentFilterForService(service, IntentFilter(RecognitionService.SERVICE_INTERFACE))
        }
        return service.flattenToShortString()
    }

    @Test
    fun `a chosen app listens, offline first, and no other takes over when it can't`() {
        ears.app = installed("com.example.dictation")
        val s = session()
        s.start()
        idle()
        assertFalse(ears.engine.value.onDevice)
        assertTrue(recognizer.lastRecognizerIntent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))
        fail(SpeechRecognizer.ERROR_NETWORK)
        assertFalse(recognizer.lastRecognizerIntent.hasExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE))
        fail(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        assertEquals(words.appNoMicrophone, assertIs<VoicePhase.Failed>(s.phase.value).message)
    }

    @Test
    fun `a chosen app that is gone isn't replaced by another`() {
        val before = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        ears.app = "com.example.gone/.Listener"
        val s = session()
        s.start()
        idle()
        assertEquals(words.appGone, assertIs<VoicePhase.Failed>(s.phase.value).message)
        assertSame(before, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    @Test
    fun `another app chosen takes over from the next time on`() {
        ears.listen()
        idle()
        val first = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        ears.cancel()
        ears.app = installed("com.example.dictation")
        assertTrue(shadowOf(first).isDestroyed)
        ears.listen()
        idle()
        assertNotSame(first, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        ears.cancel()
        ears.app = ""
        assertTrue(ears.engine.value.onDevice)
    }
}
