package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeUp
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
import org.robolectric.shadows.ShadowDialog
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A full-height sheet whose content scrolls (docs/design/design-system.md, "Sheets"): the content scrolls
 * while the sheet stays still, a drag past the content's top moves the sheet, and once the finger lets go
 * the sheet settles where it is going without bouncing. Frame by frame, with a column that scrolls
 * (`scrollable = true`) and with a lazy list of its own (`scrollable = false`, the model browser's way).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class SheetScrollTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var dismissed = 0

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(lazy: Boolean) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    LocusSheet(title = "Models", onDismiss = { dismissed++ }, scrollable = !lazy) {
                        if (lazy) {
                            LazyColumn { items(ROWS) { i -> Text("Row $i") } }
                        } else {
                            repeat(ROWS) { i -> Text("Row $i") }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
    }

    private fun sheetTop(): Float = compose.onNodeWithText("Models").getUnclippedBoundsInRoot().top.value

    /** Where the content's first row is (it scrolled away entirely when a lazy list dropped it). */
    private fun firstRowTop(): Float =
        if (compose.onAllNodesWithText("Row 0").fetchSemanticsNodes().isEmpty()) Float.NEGATIVE_INFINITY
        else compose.onNodeWithText("Row 0").getUnclippedBoundsInRoot().top.value

    /**
     * Moves the finger [steps] times by [dy] (down is positive), a frame each, noting where the sheet is.
     * One injection a step: events in one performTouchInput are only sent when its block ends.
     */
    private fun drag(steps: Int, dy: Float, seen: MutableList<Float>) = repeat(steps) {
        compose.onNodeWithText("Models").performTouchInput { moveBy(Offset(0f, dy)) }
        compose.mainClock.advanceTimeByFrame()
        seen += sheetTop()
    }

    /** Lets go in the middle of a swipe. The steps of [drag] are too far apart in time to count as one: to Compose the finger rests. */
    private fun letGoMoving() = compose.onNodeWithText("Models").performTouchInput {
        repeat(4) { moveBy(Offset(0f, 10f + it)) }
        up()
    }

    /** Where the sheet is on each of the next [frames] frames, with no finger on it. */
    private fun settle(frames: Int = 60): List<Float> = (0 until frames).map { compose.mainClock.advanceTimeByFrame(); sheetTop() }

    private fun assertSettles(path: List<Float>, what: String) {
        // Once it is moving one way it never turns back: a judder is a sheet that does.
        val steps = path.zipWithNext { a, b -> b - a }.filter { kotlin.math.abs(it) > 1f }
        assertTrue(steps.all { it > 0 } || steps.all { it < 0 }, "$what: the sheet turned back while settling: $path")
        assertEquals(path[path.size - 2], path.last(), "$what: the sheet came to rest: $path")
    }

    private fun scrollingKeepsTheSheetStill(lazy: Boolean) {
        show(lazy)
        val top = sheetTop()
        val rowTop = firstRowTop()
        val seen = ArrayList<Float>()
        compose.onNodeWithText("Row 6").performTouchInput { down(center) }
        drag(30, -20f, seen) // scroll the content up
        assertTrue(firstRowTop() < rowTop - 200f, "the content scrolled: its first row went from $rowTop to ${firstRowTop()}")
        repeat(3) { drag(8, 25f, seen); drag(8, -25f, seen) } // back and forth, the content still scrolled
        assertTrue(seen.all { it == top }, "the content scrolled and the sheet stayed at $top: $seen")
        drag(50, 25f, seen) // down past the content's top: now the sheet moves
        val pulled = sheetTop()
        assertTrue(pulled > top, "past the content's top the drag moves the sheet: $seen")
        val back = ArrayList<Float>()
        // And back up, in the same gesture, to near where it was open.
        while (sheetTop() > top + 20f && back.size < MAX_STEPS) drag(1, -10f, back)
        assertTrue(back.zipWithNext { a, b -> b <= a }.all { it }, "the sheet follows the finger back up without bouncing: $back")
        drag(10, 0f, back) // the finger rests a moment, so the release has no speed
        compose.onNodeWithText("Models").performTouchInput { up() }
        val after = settle()
        assertSettles(after, "released after a drag back up")
        assertEquals(top, after.last(), "the sheet went back to where it was open: $back then $after")
        assertEquals(0, dismissed)
    }

    @Test
    fun `a scrolling column scrolls while the sheet stays still, and the sheet settles`() = scrollingKeepsTheSheetStill(lazy = false)

    @Test
    fun `a lazy list scrolls while the sheet stays still, and the sheet settles`() = scrollingKeepsTheSheetStill(lazy = true)

    @Test
    fun `a fling up the content never moves the sheet`() {
        show(lazy = false)
        val top = sheetTop()
        val rowTop = firstRowTop()
        compose.onNodeWithText("Row 6").performTouchInput { swipeUp(durationMillis = 120) }
        assertTrue(settle().all { it == top }, "the content flung and the sheet stayed put")
        assertTrue(firstRowTop() < rowTop, "the fling scrolled the content")
    }

    @Test
    fun `dragging the header down closes the sheet, in one smooth move`() {
        show(lazy = false)
        val top = sheetTop()
        val seen = ArrayList<Float>()
        compose.onNodeWithText("Models").performTouchInput { down(center) }
        drag(20, 15f, seen)
        assertTrue(seen.last() > top && seen.zipWithNext { x, y -> y >= x }.all { it }, "the sheet follows the finger down: $seen")
        letGoMoving()
        assertSettles(settle(), "closing")
        assertEquals(1, dismissed)
    }

    private fun swipeDownFromTheTopCloses(lazy: Boolean) {
        show(lazy)
        val top = sheetTop()
        val seen = ArrayList<Float>()
        compose.onNodeWithText("Row 1").performTouchInput { down(center) }
        drag(30, 15f, seen) // the content is at its top already: the sheet follows the finger down
        assertTrue(seen.last() > top + 200f, "a drag down from the content's top moves the sheet: $seen")
        letGoMoving()
        assertSettles(settle(), "closing from the content")
        assertEquals(1, dismissed)
    }

    @Test
    fun `a swipe down from the top of a scrolling column closes the sheet`() = swipeDownFromTheTopCloses(lazy = false)

    @Test
    fun `a swipe down from the top of a lazy list closes the sheet`() = swipeDownFromTheTopCloses(lazy = true)

    @Test
    fun `a fling up a lazy list never moves the sheet`() {
        show(lazy = true)
        val top = sheetTop()
        val rowTop = firstRowTop()
        compose.onNodeWithText("Row 6").performTouchInput { swipeUp(durationMillis = 120) }
        assertTrue(settle().all { it == top }, "the list flung and the sheet stayed put")
        assertTrue(firstRowTop() < rowTop, "the fling scrolled the list")
    }

    private val filler = mutableStateOf(0.dp)

    private fun sheetNode() = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Bottom Sheet"))

    /**
     * A sheet with a status bar, its content half a status bar short of the window's height: the case
     * that bounced in a loop after a fling on a phone (#600), Settings → Models → "Add a model provider".
     */
    private fun showNearlyFullHeight() {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    LocusSheet(title = "Models", onDismiss = { dismissed++ }) {
                        Text("Row 0")
                        Spacer(Modifier.height(filler.value))
                    }
                }
            }
        }
        compose.waitForIdle()
        val window = ShadowDialog.getLatestDialog().window!!.decorView
        val statusBar = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, STATUS_BAR, 0, 0)).build()
        ViewCompat.dispatchApplyWindowInsets(composeView(window), statusBar)
        compose.waitForIdle()
        val natural = sheetNode().getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }
        filler.value = (window.height - STATUS_BAR / 2 - natural).dp
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
    }

    private fun composeView(view: View): View =
        if (view.javaClass.simpleName == "AndroidComposeView") view
        else (0 until (view as ViewGroup).childCount).firstNotNullOf { i ->
            view.getChildAt(i).let { child -> runCatching { composeView(child) }.getOrNull() }
        }

    private fun flingUpLeavesTheSheetOpen(on: String) {
        showNearlyFullHeight()
        val open = sheetNode().getUnclippedBoundsInRoot().top.value
        assertTrue(open >= STATUS_BAR, "the open sheet stays below the status bar: its top is at $open")
        compose.onNodeWithText(on).performTouchInput { swipe(center, center - Offset(0f, 400f), durationMillis = 60) }
        val after = settle(120).map { sheetNode().getUnclippedBoundsInRoot().top.value }
        assertTrue(after.takeLast(60).all { it == open }, "after a fling up on $on the sheet rests where it was open ($open): $after")
        assertEquals(0, dismissed)
    }

    @Test
    fun `a nearly full-height sheet stays put after a fling up its content (#600)`() = flingUpLeavesTheSheetOpen("Row 0")

    @Test
    fun `a nearly full-height sheet stays put after a fling up its header (#600)`() = flingUpLeavesTheSheetOpen("Models")

    private companion object {
        const val ROWS = 60
        const val MAX_STEPS = 200
        /** In px, which are dp here (mdpi). */
        const val STATUS_BAR = 24
    }
}
