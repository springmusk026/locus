package dev.locus.feature.analytics

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A figure keeps its "+": cut or broken to a second line, "at least $19.40" would read as the total. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w800dp-h800dp-mdpi")
class FigureRowTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(widthDp: Int) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            val view = ComposeView(it)
            view.setContent {
                LocusTheme(darkTheme = false) {
                    // The outer box takes the window's width, so the inner one can be narrower.
                    Box { Box(Modifier.width(widthDp.dp)) { FigureRow(Figure("Today", "≈$0.84"), Figure("7 days", "≈$106.12+"), Figure("30 days", "≈$1,219.40+")) } }
                }
            }
            it.setContentView(view)
        }
        compose.waitForIdle()
    }

    private fun bounds(text: String) = compose.onNodeWithText(text, substring = true, useUnmergedTree = true).getBoundsInRoot()

    @Test
    fun `with room the figures stand side by side`() {
        show(600)
        assertEquals(bounds("0.84").top, bounds("1,219.40+").top)
    }

    @Test
    fun `without it each has a line of its own, as wide as it needs`() {
        show(280)
        val day = bounds("0.84")
        val month = bounds("1,219.40+")
        assertTrue(month.top > day.bottom, "one under the other: $day, $month")
        assertEquals(day.height, month.height, "on one line")
        assertTrue(month.width > day.width && month.right <= 280.dp, "whole: ${month.width}")
    }
}
