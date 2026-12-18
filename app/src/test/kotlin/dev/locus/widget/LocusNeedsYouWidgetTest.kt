package dev.locus.widget

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceTheme
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.widget.NeedsYouKind
import dev.locus.core.data.widget.NeedsYouWidgetItem
import dev.locus.core.data.widget.NeedsYouWidgetModel
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/**
 * What the Needs you widget draws in each state (docs/design/needs-you.md, "The widget"): its content composed into
 * RemoteViews by Glance and applied to a real view, so the test reads the text a launcher would show.
 */
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocusNeedsYouWidgetTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    /** The widget at [height] for [model], applied: every view, then the texts in order. */
    private suspend fun draw(model: NeedsYouWidgetModel, height: Int = 188): View {
        val result = GlanceRemoteViews().compose(app, DpSize(250.dp, height.dp)) {
            GlanceTheme(colors = NeedsYouWidgetColors) { NeedsYouContent(app, model) }
        }
        return result.remoteViews.apply(app, FrameLayout(app))
    }

    private fun View.texts(): List<String> = when (this) {
        is TextView -> listOf(text.toString())
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).texts() }
        else -> emptyList()
    }.filter { it.isNotEmpty() }

    private fun View.find(text: String): View? = when {
        this is TextView && this.text.toString() == text -> this
        this is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find(text) }
        else -> null
    }

    /** The view a tap on [view] reaches: it, or the nearest parent with a click; null when a tap does nothing. */
    private fun clickOwner(view: View): View? = generateSequence(view) { it.parent as? View }.firstOrNull { it.hasOnClickListeners() }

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
}
