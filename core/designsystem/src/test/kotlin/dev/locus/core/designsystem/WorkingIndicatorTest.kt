package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The working indicator (Working.kt) moves only when animations are on, stands still with "Remove
 * animations", and is there exactly while the work runs, saying what it said before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WorkingIndicatorTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun animatorScale(scale: Float) {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
    }

    @Test
    fun `with Remove animations on the sweep stands still`() {
        animatorScale(0f)
        var reduce: Boolean? = null
        var phase: (() -> Float)? = null
        show {
            reduce = rememberReduceMotion()
            phase = rememberWorkingPhase()
        }
        compose.waitForIdle()
        assertEquals(true, reduce)
        assertNull(phase, "no transition runs while animations are off")
    }

    @Test
    fun `with animations on the sweep travels left to right over one loop`() {
        animatorScale(1f)
        compose.mainClock.autoAdvance = false
        var reduce: Boolean? = null
        var phase: (() -> Float)? = null
        show {
            reduce = rememberReduceMotion()
            phase = rememberWorkingPhase()
        }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(false, reduce)
        val start = assertNotNull(phase).invoke()
        compose.mainClock.advanceTimeBy(Motion.SWEEP_MS / 2L)
        val half = assertNotNull(phase).invoke()
        assertTrue(half > start && half in 0.3f..0.7f, "halfway through a loop the light is mid-way: $start → $half")
    }

    @Test
    fun `the working line shows while the work runs and goes when it is done`() {
        animatorScale(0f)
        var running by mutableStateOf(true)
        show { if (running) WorkingStatusLine("Thinking…") }
        // TalkBack reads the label as before; the mark adds nothing to it.
        compose.onNodeWithText("Thinking…").assertExists()
        running = false
        compose.waitForIdle()
        compose.onNodeWithText("Thinking…").assertDoesNotExist()
    }
}
