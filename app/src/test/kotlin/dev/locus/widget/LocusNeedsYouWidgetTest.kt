package dev.locus.widget

import android.app.Application
import android.view.View
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.widget.NeedsYouKind
import dev.locus.core.data.widget.NeedsYouWidgetItem
import dev.locus.core.data.widget.NeedsYouWidgetModel
import dev.locus.core.designsystem.WidgetFill
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What the Needs you widget draws in each state (docs/design/needs-you.md, "The widget"): its content composed into
 * RemoteViews by Glance and applied to a real view, so the test reads the text a launcher would show.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class LocusNeedsYouWidgetTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    /** The widget at [height] for [model], applied: every view, then the texts in order. */
    private suspend fun draw(model: NeedsYouWidgetModel, height: Int = 188): View = drawWidget(app, height = height) { NeedsYouContent(app, model) }

    private val rows = listOf(
        NeedsYouWidgetItem(NeedsYouKind.APPROVAL, "Trip to Lisbon", false, "a"),
        NeedsYouWidgetItem(NeedsYouKind.WAITING, null, true, "secret"),
        NeedsYouWidgetItem(NeedsYouKind.PROPOSAL, "Morning inbox", false, null),
    )

    @Test
    fun `the count and the first rows, each one tappable`() = runTest {
        val view = draw(NeedsYouWidgetModel.Shown(5, rows))
        assertEquals(
            listOf("5 things need you", "Trip to Lisbon", "Needs your approval", "Locked chat", "Waiting for you", "Morning inbox", "Proposed an action"),
            view.texts(),
        )
        // The header opens Needs you (the whole widget's tap); each row has a tap of its own.
        val owners = listOf("5 things need you", "Trip to Lisbon", "Locked chat", "Morning inbox").map { assertNotNull(clickOwner(view.find(it)!!), it) }
        assertEquals(4, owners.toSet().size)
    }

    @Test
    fun `a two-cell widget shows the count and one row`() = runTest {
        assertEquals(listOf("5 things need you", "Trip to Lisbon", "Needs your approval"), draw(NeedsYouWidgetModel.Shown(5, rows), height = 110).texts())
    }

    @Test
    fun `empty, loading, failed and Lock Locus on`() = runTest {
        assertEquals(listOf("Nothing needs you"), draw(NeedsYouWidgetModel.Shown(0)).texts())
        assertEquals(listOf("Needs you", "Loading…"), draw(NeedsYouWidgetModel.Loading).texts())
        assertEquals(listOf("Needs you", "Couldn't check what's waiting. Tap to open Locus."), draw(NeedsYouWidgetModel.Failed).texts())
        val hidden = draw(NeedsYouWidgetModel.Shown(2, hidden = true))
        assertEquals(listOf("2 things need you", "Open Locus to see what's waiting."), hidden.texts())
        // The whole widget opens Needs you, so a tap still goes through Locus's lock.
        assertNotNull(clickOwner(hidden.find("Open Locus to see what's waiting.")!!))
    }

    @Test
    fun `a row without a title is its state alone`() = runTest {
        val texts = draw(NeedsYouWidgetModel.Shown(1, listOf(NeedsYouWidgetItem(NeedsYouKind.QUESTION, null, false, "a")))).texts()
        assertEquals(listOf("1 thing needs you", "Asks you a question"), texts)
        assertFalse("Locked chat" in texts)
    }

    @Test
    fun `it is amber while something waits for an answer, and results to read don't make it so`() = runTest {
        val result = NeedsYouWidgetItem(NeedsYouKind.RESULT, "Morning news", false, "r")
        // Only results: counted for what they are, on the surface of a widget with nothing to say.
        val read = draw(NeedsYouWidgetModel.Shown(0, listOf(result), results = 2))
        assertEquals(listOf("2 new results", "Morning news", "New result"), read.texts())
        assertEquals(draw(NeedsYouWidgetModel.Shown(0)).surface(), read.surface())
        // A question among them: that is what's counted, and the widget turns amber.
        val asks = draw(NeedsYouWidgetModel.Shown(1, listOf(rows[0], result), results = 1))
        assertEquals(listOf("1 thing needs you", "Trip to Lisbon", "Needs your approval", "Morning news", "New result"), asks.texts())
        assertEquals(WidgetFill.Waiting.fill.first.toArgb(), asks.surface())
        // With Lock Locus on the counts show, and still nothing else.
        assertEquals(listOf("2 new results", "Open Locus to see what's waiting."), draw(NeedsYouWidgetModel.Shown(0, hidden = true, results = 2)).texts())
    }

    @Test
    fun `a long count in a narrow widget wraps instead of being cut`() {
        assertEquals(2, WidgetLayout.needsYou(188f, 1f, items = 3, titleLines = 2).titleLines)
        assertEquals(2, WidgetLayout.needsYou(188f, 1f, items = 3, titleLines = 2).rows)
        // Three lines wide in the large size: two in the small one.
        assertEquals(WidgetLayout.NeedsYou(titleLines = 2, smallTitle = true, note = 0, rows = 0), WidgetLayout.needsYou(80f, 1f, items = 3, titleLines = 3))
    }

    @Test
    fun `the note gets the lines there are, so none is drawn cut through`() {
        assertEquals(2, WidgetLayout.needsYou(110f, 1f, items = 0, hasNote = true).note)
        assertEquals(0, WidgetLayout.needsYou(110f, 2f, items = 0, hasNote = true).note)
        assertEquals(1, WidgetLayout.needsYou(130f, 2f, items = 0, hasNote = true).note)
    }

    @Test
    @Config(qualifiers = "+ar-ldrtl")
    fun `Arabic's taller lines are counted as tall as they are drawn`() = runTest {
        val view = draw(NeedsYouWidgetModel.Shown(3, rows))
        val last = view.texts().last().let { view.find(it)!! }
        val bottom = android.graphics.Rect().also { last.getDrawingRect(it); (view as android.view.ViewGroup).offsetDescendantRectToMyCoords(last, it) }.bottom
        assertTrue(bottom <= view.height, "the last line ends at $bottom of ${view.height}")
        assertTrue(last.height >= (last as android.widget.TextView).layout.height, "the last line is cut")
    }
}
