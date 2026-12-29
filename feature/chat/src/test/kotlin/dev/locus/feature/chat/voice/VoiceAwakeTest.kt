package dev.locus.feature.chat.voice

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.down
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.up
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ToolRisk
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The screen while voice mode is open, holding the circle, and what the recognizer is asked for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class VoiceAwakeTest {

    @get:Rule val compose = createEmptyComposeRule()

    private lateinit var scenario: ActivityScenario<ComponentActivity>
    private lateinit var activity: ComponentActivity
    private var phase by mutableStateOf<VoicePhase>(VoicePhase.Listening("", ListenFor.MESSAGE))
    private var open by mutableStateOf(true)

    @Before
    fun host() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { activity = it }
    }

    @After
    fun close() = scenario.close()

    private fun View.keepsOn(): Boolean = keepScreenOn || (this is ViewGroup && (0 until childCount).any { getChildAt(it).keepsOn() })

    private fun screenStaysOn(p: VoicePhase): Boolean {
        phase = p
        compose.waitForIdle()
        return activity.window.decorView.keepsOn()
    }

    @Test
    fun `the screen stays on only while voice mode talks, listens or waits for the agent`() {
        scenario.onActivity { it.setContent { if (open) KeepScreenOn(phase) } }
        val request = ApprovalRequest("c", "k", "run_command", ToolRisk.EXECUTE, "Run `ls`", "{}", flags = emptySet(), lineSaysAll = true)
        val on = listOf(
            VoicePhase.Listening("", ListenFor.MESSAGE), VoicePhase.Speaking("Hi", SpeechKind.REPLY), VoicePhase.Working("Thinking"),
            VoicePhase.Listening("", ListenFor.STOP),
        )
        val off = listOf(
            VoicePhase.Idle("Tap to talk"), VoicePhase.Paused("Paused"), VoicePhase.Failed("No connection."), VoicePhase.TapScreen("Tap"),
            VoicePhase.TapApproval(request, "Tap"), VoicePhase.Ended,
        )
        for (p in off) {
            on.forEach { assertTrue(screenStaysOn(it), "$it") }
            assertFalse(screenStaysOn(p), "$p")
        }
        assertTrue(screenStaysOn(on.first()))
        open = false
        compose.waitForIdle()
        assertFalse(activity.window.decorView.keepsOn(), "voice mode closed")
    }

    @Test
    fun `a long task lets the screen go off, spoken status or not, until someone talks again`() {
        compose.mainClock.autoAdvance = false
        phase = VoicePhase.Working("Thinking")
        scenario.onActivity { it.setContent { KeepScreenOn(phase) } }
        compose.mainClock.advanceTimeBy(WORKING_AWAKE_MS / 2)
        assertTrue(screenStaysOn(VoicePhase.Speaking("Still working.", SpeechKind.STATUS)))
        compose.mainClock.advanceTimeBy(WORKING_AWAKE_MS / 2 + 1_000)
        assertFalse(screenStaysOn(VoicePhase.Working("Thinking")))
        phase = VoicePhase.Speaking("Done.", SpeechKind.REPLY)
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue(activity.window.decorView.keepsOn())
    }

    @Test
    fun `holding the circle and letting go, a tap, and Send now`() {
        val did = mutableListOf<String>()
        scenario.onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    VoiceScreen(
                        phase, 0f, VoiceEngine("On-device recognition", true, "On this phone."), null,
                        onTap = { did += "tap" }, onAnswer = { _, _ -> }, onExit = {},
                        sending = VoiceSending(onHold = { did += "hold" }, onRelease = { did += "release" }),
                    )
                }
            }
        }
        val orb = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Done talking")).and(hasClickAction()))
        orb.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals(listOf("hold"), did)
        orb.performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(listOf("hold", "release"), did)
        orb.performClick()
        compose.waitForIdle()
        assertEquals(listOf("hold", "release", "tap"), did)
        compose.onNodeWithText("Send now").assertDoesNotExist()
        phase = VoicePhase.Listening("call mum", ListenFor.MESSAGE)
        compose.onNodeWithText("Send now").performClick()
        assertEquals("tap", did.last())
        assertEquals(4, did.size)
    }

    private class Nobody : VoiceMouth, VoiceAgent {
        override fun speak(text: String, id: Int) = Unit
        override fun stop() = Unit
        override fun send(text: String) = Unit
        override fun answer(callId: String, approved: Boolean) = Unit
    }

    private fun words(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    @Test
    fun `the recognizer is asked to wait and give parts, and words of a cancelled session are dropped`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var session: VoiceSession? = null
        val ears = SystemEars(context, VoiceWords()) { session }
        session = VoiceSession(ears, Nobody(), Nobody(), { 0L })
        shadowOf(context.packageManager).apply {
            val service = ComponentName(context, "Recognizer")
            addServiceIfNotPresent(service)
            addIntentFilterForService(service, android.content.IntentFilter("android.speech.RecognitionService"))
        }
        session.start()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val shadow = shadowOf(org.robolectric.shadows.ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        val asked = shadow.lastRecognizerIntent
        assertEquals(VoiceTurn.PAUSE_MS, asked.getLongExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 0))
        assertEquals(
            RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
            asked.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION),
        )
        // Not ready yet, so these are another session's.
        shadow.triggerOnResults(words("old words"))
        assertEquals("", (session.phase.value as VoicePhase.Listening).partial)
        shadow.triggerOnReadyForSpeech(Bundle())
        shadow.triggerOnResults(words("new words"))
        assertEquals("new words", (session.phase.value as VoicePhase.Listening).partial)
    }
}
