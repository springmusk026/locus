package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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

/**
 * The live dot's halo moves on every frame without recomposing the dot (#719): the animation is read
 * where the halo is drawn, so a frame only redraws it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StatusDotFramesTest {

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

    @Test
    fun `a live dot's frames don't recompose it`() {
        compose.mainClock.autoAdvance = false
        var compositions = 0
        // Materialised each time the dot's own body runs: counts the dot's compositions, not its parent's.
        val probe = Modifier.composed {
            SideEffect { compositions++ }
            Modifier
        }
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { StatusDot(Tone.Live, probe) } }
        }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, compositions, "composed once")
        // A loop and a half of the pulse, frame by frame.
        repeat(FRAMES) { compose.mainClock.advanceTimeBy(FRAME_MS) }
        assertEquals(1, compositions, "frames redraw the halo without recomposing the dot")
    }

    private companion object {
        const val FRAME_MS = 16L
        val FRAMES = (Motion.PULSE_MS * 3 / 2 / FRAME_MS).toInt()
    }
}
