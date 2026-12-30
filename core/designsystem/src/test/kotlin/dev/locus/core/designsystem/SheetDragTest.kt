package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A sheet under a finger (SheetUpkeep.kt; docs/design/design-system.md, "How a sheet comes and goes"): what Material's
 * sheet does while it is held, caught or grows, which no still picture shows.
 *
 * The finger moves in the window, not in the sheet, which moves with it, and never by the same distance twice in a
 * row: a sheet that keeps up exactly leaves it where it was on the sheet, and Compose drops that event.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class SheetDragTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var open by mutableStateOf<String?>(TITLE)
    private var lines by mutableIntStateOf(0)
    private var version by mutableIntStateOf(1)
    private val closedBy = mutableListOf<Int>()
    private var tapped = 0
    private var finger = Offset.Zero

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    private fun show(rows: Int = 40, dismissible: Boolean = true, unsaved: Boolean = false, pages: Boolean = false) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    if (pages) SheetPages(open) { Sheet(version, rows, dismissible, unsaved) } else SheetFor(open) { Sheet(version, rows, dismissible, unsaved) }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
    }

    @Composable
    private fun Sheet(version: Int, rows: Int, dismissible: Boolean, unsaved: Boolean) {
        LocusSheet(title = TITLE, onDismiss = { closedBy += version; open = null }, dismissible = dismissible, unsavedChanges = unsaved) {
            Button(onClick = { tapped++ }) { Text("Tap") }
            repeat(rows) { i -> Text("Row $i") }
            if (lines > 0) Spacer(Modifier.height((lines * 24).dp))
        }
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun top(): Float = compose.onNodeWithText(TITLE).getUnclippedBoundsInRoot().top.value
    private fun frames(count: Int) = repeat(count) { compose.mainClock.advanceTimeByFrame() }
    private fun framesUntil(happens: () -> Boolean) {
        repeat(SETTLED) { if (happens()) return else frames(1) }
        assertTrue(happens(), "didn't happen within $SETTLED frames")
    }

    private fun window() = compose.onAllNodes(isDialog()).onFirst()

    private fun down(on: String = TITLE) {
        val at = compose.onNodeWithText(on).getUnclippedBoundsInRoot()
        finger = Offset((at.left.value + at.right.value) / 2, (at.top.value + at.bottom.value) / 2)
        window().performTouchInput { down(finger) }
    }

    /** [steps] is even, so the finger ends [steps] * [by] further. */
    private fun move(steps: Int, by: Float) {
        window().performTouchInput {
            repeat(steps) { i ->
                finger += Offset(0f, by + if (i % 2 == 0) UNEVEN else -UNEVEN)
                moveTo(finger)
            }
        }
    }

    private fun rest() {
        window().performTouchInput { advanceEventTime(200) }
        frames(3)
    }

    private fun up() = window().performTouchInput { up() }

    @Test
    fun `a slow swipe that is still moving when it is let go closes the sheet`() {
        show()
        down()
        move(8, by = 12f)
        up()
        frames(SETTLED)
        assertEquals(listOf(1), closedBy)
        assertFalse(shown(TITLE))
    }

    @Test
    fun `a sheet let go at rest goes to the nearer end`() {
        show()
        val at = top()
        down()
        move(20, by = 12f)
        rest()
        up()
        frames(SETTLED)
        assertEquals(at, top(), "less than half way down: back up")
        down()
        move(40, by = 12f)
        rest()
        up()
        frames(SETTLED)
        assertEquals(listOf(1), closedBy, "past the middle: closed")
    }

    private fun questionWaitsForTheFinger(pages: Boolean) {
        show(unsaved = true, pages = pages)
        val at = top()
        down()
        move(40, by = 12f)
        frames(2)
        assertTrue(top() > at + 400f, "past the middle")
        assertFalse(shown(QUESTION), "not while the sheet is held")
        move(36, by = -12f)
        up()
        frames(SETTLED)
        assertFalse(shown(QUESTION), "pulled back up: there is nothing to ask")
        assertEquals(at, top())

        down()
        move(40, by = 12f)
        up()
        frames(SETTLED)
        assertTrue(shown(QUESTION), "let go past the middle")
        assertEquals(at, top(), "with the form still there")
        assertEquals(emptyList(), closedBy)
    }

    @Test
    fun `the question about unsaved text waits until the finger lets go`() = questionWaitsForTheFinger(pages = false)

    @Test
    fun `the question waits in a sheet with pages too`() = questionWaitsForTheFinger(pages = true)

    @Test
    fun `a sheet caught on its way out stays under the finger and can be pulled back`() {
        show()
        val at = top()
        down()
        move(12, by = 15f)
        up()
        frames(1)
        framesUntil { top() >= at + CAUGHT_AT }
        down()
        move(4, by = 6f)
        frames(3)
        assertTrue(shown(TITLE), "still there")
        assertEquals(emptyList(), closedBy)
        move(36, by = -18f)
        up()
        frames(SETTLED)
        assertEquals(at, top(), "open again")
        assertEquals(emptyList(), closedBy)
    }

    @Test
    fun `a swipe does what closing means now, not what it meant when the sheet opened`() {
        show()
        version = 2
        frames(3)
        down()
        move(20, by = 15f)
        up()
        frames(SETTLED)
        assertEquals(listOf(2), closedBy)
    }

    @Test
    fun `a sheet that must stay open is there after it grew under the finger`() {
        show(rows = 12, dismissible = false)
        val open = top()
        down()
        move(36, by = 15f)
        assertTrue(top() > open + 400f, "past the middle")
        lines++
        frames(2)
        up()
        // The next lines come while it settles and after.
        repeat(4) { lines++; frames(5) }
        frames(SETTLED)
        lines++
        frames(SETTLED)
        assertEquals(open, top(), "hidden, its window would block the screen")
        down("Tap")
        up()
        frames(3)
        assertEquals(1, tapped)
    }

    @Test
    fun `the buttons in a sheet that grew under the finger still work`() {
        show(rows = 8)
        down()
        move(6, by = 10f)
        lines++
        frames(2)
        move(4, by = -10f)
        up()
        frames(SETTLED)
        down("Tap")
        up()
        frames(3)
        assertEquals(1, tapped)
    }

    private fun closedWhileItOpens(from: Float = 700f, close: () -> Unit) {
        open = null
        show()
        scenario!!.onActivity { open = TITLE }
        frames(1)
        framesUntil { shown(TITLE) && top() <= from }
        assertTrue(top() > 110f, "still on its way in, at ${top()}")
        close()
        frames(SETTLED)
        assertEquals(listOf(1), closedBy, "a sheet that is gone but not closed leaves its window over the app")
        assertFalse(shown(TITLE))
    }

    @Test
    fun `a tap outside while the sheet opens closes it`() = closedWhileItOpens {
        window().performTouchInput { click(Offset(180f, 20f)) }
    }

    @Test
    fun `Back while the sheet opens closes it`() = closedWhileItOpens(from = 300f) { // Material takes Back from the middle on
        scenario!!.onActivity { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
    }

    @Test
    fun `a flick down while the sheet opens closes it`() = closedWhileItOpens(from = 300f) {
        down("Row 1")
        move(6, by = 20f)
        up()
    }

    private fun grewWhileItsContentWasDragged(letGoAfter: () -> Unit) {
        show(rows = 12, dismissible = false)
        val at = top()
        down("Row 1")
        move(36, by = 15f)
        lines++
        frames(2)
        letGoAfter()
        up()
        frames(SETTLED)
        assertEquals(at, top())
        down("Tap")
        up()
        frames(3)
        assertEquals(1, tapped)
    }

    @Test
    fun `a sheet that must stay open comes back after it grew while its content was dragged`() = grewWhileItsContentWasDragged {}

    @Test
    fun `it comes back too when the finger lets go higher up or later`() = grewWhileItsContentWasDragged {
        move(10, by = -20f)
        frames(20)
        lines++
        frames(2)
    }

    @Test
    fun `a short form waits for the finger too`() {
        show(rows = 3, unsaved = true)
        val at = top()
        down()
        move(14, by = 12f)
        frames(2)
        assertTrue(top() > at + 100f, "past the middle")
        assertFalse(shown(QUESTION))
        up()
        frames(SETTLED)
        assertTrue(shown(QUESTION))
    }

    @Test
    fun `a question closed as it opens can be asked again`() {
        show(rows = 3, unsaved = true)
        window().performTouchInput { click(Offset(180f, 20f)) }
        framesUntil { shown(QUESTION) }
        frames(3)
        compose.onAllNodes(isDialog()).onLast().performTouchInput { click(Offset(180f, 20f)) }
        frames(SETTLED)
        assertFalse(shown(QUESTION), "the second tap closed it")
        assertTrue(shown(TITLE), "and the form is still there")
        window().performTouchInput { click(Offset(180f, 20f)) }
        framesUntil { shown(QUESTION) }
    }

    /** What the keyboard does to a sheet: another height with every frame, which restarts the sheet's movement each time. */
    private fun growWithEveryFrame() = repeat(12) {
        lines++
        frames(1)
    }

    @Test
    fun `a sheet that opens while the keyboard goes stays open`() {
        open = null
        show(rows = 3)
        scenario!!.onActivity { open = TITLE }
        framesUntil { shown(TITLE) && top() < 790f }
        growWithEveryFrame()
        frames(SETTLED)
        assertEquals(emptyList(), closedBy)
        assertTrue(shown(TITLE))
        down("Tap")
        up()
        frames(3)
        assertEquals(1, tapped)
    }

    @Test
    fun `a sheet that closes while the keyboard goes still closes`() {
        show(rows = 3)
        window().performTouchInput { click(Offset(180f, 20f)) }
        frames(2)
        growWithEveryFrame()
        frames(SETTLED)
        assertEquals(listOf(1), closedBy)
        assertFalse(shown(TITLE))
    }

    @Test
    fun `a page that closing leads to is in view, and closes in turn`() {
        var step by mutableStateOf<String?>("Sign in")
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    SheetPages(step, page = { name -> name }) { name ->
                        LocusSheet(title = name, onDismiss = { step = if (name == "Sign in") "Review" else null }) { repeat(6) { i -> Text("$name $i") } }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        fun swipeAway(title: String) {
            down(title)
            move(12, by = 15f)
            up()
            frames(SETTLED)
        }
        swipeAway("Sign in")
        assertTrue(shown("Review"))
        assertTrue(compose.onNodeWithText("Review").getUnclippedBoundsInRoot().top.value < 700f, "in view, not under the screen's edge")
        swipeAway("Review")
        assertFalse(shown("Review"))
        assertEquals(null, step)
    }

    @Test
    fun `with Remove animations a sheet let go is where it goes at once`() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        show()
        val at = top()
        down()
        move(20, by = 12f)
        rest()
        up()
        frames(3)
        assertEquals(at, top())
    }

    private companion object {
        const val TITLE = "Models"
        const val QUESTION = "Discard your changes?"
        const val UNEVEN = 1.5f
        /** Past the middle of the way out, in px, which are dp here. */
        const val CAUGHT_AT = 450f
        const val SETTLED = 100
    }
}
