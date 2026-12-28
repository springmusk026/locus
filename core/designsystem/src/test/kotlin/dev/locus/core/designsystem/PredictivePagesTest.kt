package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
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
import kotlin.test.assertFalse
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

    /** The page showing; a test can change it, as data arriving would. */
    private var page by mutableStateOf("file")

    /**
     * "list" under "file" (and under "other"); each shows the state it's given ("under" is what the peek
     * shows). Without [peek] there's no page underneath yet, but back is still the screen's.
     */
    private fun show(animatorScale: Float = 1f, peek: Boolean = true) {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, animatorScale)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    val previous = "list".takeIf { peek && page != "list" }
                    val transition = rememberPredictivePages(page, previous, enabled = page != "list") { backs++; page = "list" }
                    pages = transition
                    PredictivePages(transition, page, live = "live $page", depth = { listOf("list", "file", "other").indexOf(it) }, previous = previous, under = "under") { p, shown ->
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
    fun `a page that changes mid-gesture is where a cancel leaves it`() {
        show()
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.4f)) }
        assertEquals("list", pages!!.targetState)
        // The page's data arrives while the finger is down: the transition goes to the new page.
        scenario!!.onActivity { page = "other" }
        compose.waitForIdle()
        back { it.dispatchOnBackProgressed(event(0.6f)) }
        assertEquals("other", pages!!.targetState, "the gesture no longer seeks once the page has changed")
        back { it.dispatchOnBackCancelled() }
        assertEquals(0, backs)
        assertEquals("other", pages!!.currentState, "not back to the page the gesture started on")
        assertEquals("other", pages!!.targetState)
        compose.onNodeWithText("other: live other").assertExists()
        compose.onNodeWithText("file: live file").assertDoesNotExist()
    }

    @Test
    fun `with no page to peek at yet, back is still the screen's`() {
        show(peek = false)
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.5f)) }
        assertEquals("file", pages!!.targetState, "nothing to peek at")
        back { it.onBackPressed() }
        assertEquals(1, backs)
        compose.onNodeWithText("list: live list").assertExists()
    }

    @Test
    fun `a cancel settles back only while the transition still heads for the page underneath`() {
        assertTrue(settlesBack(seeked = true, target = "list", to = "list"))
        assertFalse(settlesBack(seeked = true, target = "other", to = "list"), "the page changed mid-gesture")
        assertFalse(settlesBack(seeked = false, target = "file", to = "list"), "never peeked (reduced motion)")
        assertFalse(settlesBack(seeked = true, target = "file", to = null))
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

    /** "list" with "file" over it, each a long list. */
    private fun showLists() {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    val transition = rememberPredictivePages(page, "list".takeIf { page == "file" }) { page = "list" }
                    PredictivePages(transition, page, depth = { listOf("list", "file").indexOf(it) }) { p ->
                        LazyColumn(Modifier.fillMaxSize().testTag(p)) { items(200) { i -> Text("$p row $i") } }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun goTo(to: String) {
        scenario!!.onActivity { page = to }
        compose.waitForIdle()
    }

    @Test
    fun `back finds the page underneath where it was left, and a page opened again starts at its top`() {
        page = "list"
        showLists()
        compose.onNodeWithTag("list").performScrollToIndex(120)
        goTo("file")
        compose.onNodeWithTag("file").performScrollToIndex(80)
        goTo("list")
        compose.onNodeWithText("list row 120").assertExists()
        goTo("file")
        compose.onNodeWithText("file row 0").assertExists()
        compose.onNodeWithText("file row 80").assertDoesNotExist()
    }

    @Test
    fun `the page under the finger is where it was left too`() {
        page = "list"
        showLists()
        compose.onNodeWithTag("list").performScrollToIndex(120)
        goTo("file")
        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.4f)) }
        compose.onNodeWithText("list row 120").assertExists()
    }

    @Test
    fun `arriving at a page forgets those over it and beside it, not those under it`() {
        val pages = PagesUnder()
        assertEquals(emptyList(), pages.arrive("hub", 0))
        assertEquals(emptyList(), pages.arrive("models", 1))
        assertEquals(emptyList(), pages.arrive("model", 2))
        assertEquals(listOf("model"), pages.arrive("models", 1))
        assertEquals(listOf("models"), pages.arrive("network", 1), "opened in its place")
        assertEquals(listOf("network"), pages.arrive("hub", 0))
    }
}
