package dev.locus.widget

import android.app.Application
import android.content.Intent
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.data.usage.Money
import dev.locus.core.data.widget.UsageFigure
import dev.locus.core.data.widget.UsageWidgetModel
import dev.locus.core.designsystem.WidgetFill
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** What the usage widget draws (docs/design/android-bridge.md, "The usage widget"). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class LocusUsageWidgetTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    private suspend fun draw(model: UsageWidgetModel, width: Int, height: Int) = drawWidget(app, width, height) { UsageContent(app, model, Intent("open")) }

    @Test
    fun `it is red only at a limit, and only where the line that says so fits`() = runTest {
        val model = UsageWidgetModel(UsageFigure.Spend(1.24, false), tokens = 1_240_000)
        val stopped = model.copy(limit = LimitHeadline.Balance("OpenRouter", Money(0.0, "USD"), exhausted = true))
        val red = draw(stopped, 167, 188)
        assertEquals(WidgetFill.Stopped.fill.first.toArgb(), red.surface())
        assertTrue(red.texts().any { "OpenRouter" in it }, "${red.texts()}")
        assertNotEquals(red.surface(), draw(model, 167, 188).surface())
        // No room for the words, so no colour that nothing explains.
        val small = draw(stopped, 110, 80)
        assertTrue(small.texts().none { "OpenRouter" in it })
        assertNotEquals(red.surface(), small.surface())
    }

    @Test
    fun `a token count is said whole in the smallest tile`() = runTest {
        val figure = draw(UsageWidgetModel(UsageFigure.Tokens(1_240_000)), 110, 110).find("1.2M tokens") as TextView
        assertEquals(0, (0 until figure.lineCount).sumOf { figure.layout.getEllipsisCount(it) })
    }
}
