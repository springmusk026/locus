package dev.locus.widget

import android.app.Application
import android.content.Intent
import android.view.View
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.widget.WidgetModel
import dev.locus.core.data.widget.WidgetSays
import dev.locus.core.data.widget.WidgetStatus
import dev.locus.core.data.widget.WidgetTone
import dev.locus.core.designsystem.WidgetFill
import dev.locus.core.designsystem.WidgetSizes
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** What the status widget draws in each state (docs/design/android-bridge.md, "The widget"). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class LocusWidgetTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    private suspend fun draw(status: WidgetStatus, width: Int = 250, height: Int = 188): View =
        drawWidget(app, width, height) { StatusContent(app, WidgetModel(status), Intent("ask"), Intent("open")) }

    private val waiting = WidgetStatus(WidgetSays.Waiting(1, 0), WidgetTone.WAITING, "a")

    @Test
    fun `it is amber only while something waits for the user, and says so`() = runTest {
        val amber = draw(waiting)
        assertEquals(listOf("1 approval waiting", "Ask Locus"), amber.texts())
        assertEquals(WidgetFill.Waiting.fill.first.toArgb(), amber.surface())
        val idle = draw(WidgetStatus.IDLE)
        assertNotEquals(amber.surface(), idle.surface())
        assertEquals(idle.surface(), draw(WidgetStatus(WidgetSays.Working(), WidgetTone.WORKING, "a")).surface())
    }

    @Test
    fun `Ask Locus and the status are two taps, and Ask Locus is a full touch target`() = runTest {
        val view = draw(waiting)
        val ask = clickOwner(view.find("Ask Locus")!!)!!
        assertNotEquals(ask, clickOwner(view.find("1 approval waiting")!!))
        assertTrue(ask.height >= WidgetSizes.button.value * app.resources.displayMetrics.density, "${ask.height}px tall")
    }

    @Test
    fun `a long status takes a second line instead of being cut`() = runTest {
        val long = WidgetStatus(WidgetSays.Waiting(2, 1), WidgetTone.WAITING, "a")
        val texts = draw(long)
        val title = texts.find("2 approvals, 1 question waiting") as android.widget.TextView
        assertEquals(2, title.lineCount)
        assertEquals(0, title.layout.getEllipsisCount(1))
    }

    @Test
    fun `at its smallest it still says the whole status`() = runTest {
        val title = draw(waiting, width = 180, height = 110).find("1 approval waiting") as android.widget.TextView
        assertEquals(1, title.lineCount)
        assertEquals(0, title.layout.getEllipsisCount(0))
    }
}
