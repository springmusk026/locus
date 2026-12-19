package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Predictive back between a screen's own pages (PredictivePages.kt; docs/design/design-system.md, "Page
 * motion"): the gesture peeks at the page underneath, letting go goes there (onBack once), cancelling
 * stays put without calling it. With Remove animations there's no peek, and release still goes back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PredictivePagesTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var backs = 0
    private var pages: SeekableTransitionState<String>? = null

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    /** Two pages, "list" under "file"; each shows the state it's given ("under" is what the peek shows). */
    private fun show(animatorScale: Float = 1f) {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, animatorScale)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    var page by remember { mutableStateOf("file") }
                    val previous = "list".takeIf { page == "file" }
                    val transition = rememberPredictivePages(page, previous) { backs++; page = "list" }
                    pages = transition
                    PredictivePages(transition, page, live = "live $page", depth = { if (it == "list") 0 else 1 }, previous = previous, under = "under") { p, shown ->
                        Text("$p: $shown")
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun back(step: (androidx.activity.OnBackPressedDispatcher) -> Unit) {
        scenario!!.onActivity { step(it.onBackPressedDispatcher) }
        compose.waitForIdle()
    }

    private fun event(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    @Test
    fun `a cancelled gesture peeks at the page underneath and settles back without going there`() {
        show()
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.4f)) }
        assertEquals("list", pages!!.targetState, "the gesture seeks towards the page underneath")
        assertTrue(pages!!.fraction > 0f)
        compose.onNodeWithText("list: under").assertExists()
        compose.onNodeWithText("file: live file").assertExists()

        back { it.dispatchOnBackCancelled() }
        assertEquals(0, backs)
        assertEquals("file", pages!!.currentState)
        assertEquals("file", pages!!.targetState)
        compose.onNodeWithText("file: live file").assertExists()
        compose.onNodeWithText("list: under").assertDoesNotExist()
    }

    @Test
    fun `a committed gesture goes back once`() {
        show()
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.6f)) }
        back { it.onBackPressed() }
        assertEquals(1, backs)
        assertEquals("list", pages!!.currentState)
        compose.onNodeWithText("list: live list").assertExists()
        compose.onNodeWithText("file: live file").assertDoesNotExist()
        // On the bottom page the handler is off: back is the app's, not this screen's.
        scenario!!.onActivity { assertEquals(false, it.onBackPressedDispatcher.hasEnabledCallbacks()) }
    }

    @Test
    fun `with Remove animations the gesture doesn't peek, and release still goes back`() {
        show(animatorScale = 0f)
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.5f)) }
        assertEquals("file", pages!!.targetState, "no peek")
        compose.onNodeWithText("list: under").assertDoesNotExist()
        back { it.dispatchOnBackCancelled() }
        assertEquals(0, backs)
        compose.onNodeWithText("file: live file").assertExists()

        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.5f)) }
        back { it.onBackPressed() }
        assertEquals(1, backs)
        compose.onNodeWithText("list: live list").assertExists()
    }

    @Test
    fun `the gesture's progress is the peek, none with reduced motion`() {
        assertEquals(0.3f, peekFraction(0.3f, reduceMotion = false))
        assertEquals(1f, peekFraction(1.2f, reduceMotion = false))
        assertNull(peekFraction(0.3f, reduceMotion = true))
    }

    @Test
    fun `a page shows the live state when current, the peek when underneath, else what it last showed`() {
        val snapshots = PageSnapshots<String, String>(size = 2)
        snapshots.record("a", "a's list")
        snapshots.record("b", "b's list")
        assertEquals("live", snapshots.shown("b", current = "b", live = "live", previous = "a", under = "peek"))
        assertEquals("peek", snapshots.shown("a", current = "b", live = "live", previous = "a", under = "peek"))
        assertEquals("a's list", snapshots.shown("a", current = "b", live = "live", previous = "a", under = null), "no peek state: its snapshot")
        assertEquals("b's list", snapshots.shown("b", current = "a", live = "live", previous = null, under = null), "animating out: what it showed")
        assertNull(snapshots.shown("c", current = "a", live = "live", previous = null, under = null), "never shown: nothing (loading)")
        snapshots.record("c", "c's list")
        assertNull(snapshots.shown("a", current = "c", live = "live", previous = null, under = null), "only the last few pages are kept")
    }
}
