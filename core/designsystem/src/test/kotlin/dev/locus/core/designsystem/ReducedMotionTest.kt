package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
 * [entrance] plays once per visit, and Android's Remove animations (an animation scale of 0) leaves nothing to wait
 * for: content is there from its first frame and a closed sheet is gone (docs/design/design-system.md, "Motion").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ReducedMotionTest {

    /** As the window's own clock reads it from the system setting; the test clock has to be given it. */
    private object Scale : MotionDurationScale {
        override var scaleFactor = 1f
    }

    @get:Rule val compose = createEmptyComposeRule(effectContext = Scale)

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun registerHost() = shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java)).let {}

    @After
    fun closeHost() {
        scenario?.close()
        animationScale(1f)
    }

    private fun animationScale(scale: Float) {
        Scale.scaleFactor = scale
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false, content = content) } }
    }

    /** What an item drew with at each composition: how far its entrance had come. */
    private val seen = mutableListOf<Float>()

    @Composable
    private fun Item(order: Int) {
        seen += rememberEntrance(order)?.value ?: 1f
        Text("item $order")
    }

    @Test
    fun `an item fades in on its first visit`() {
        show { Item(3) }
        compose.waitForIdle()
        assertEquals(0f, seen.first())
        assertEquals(1f, seen.last())
        assertTrue(seen.any { it > 0f && it < 1f }, "$seen")
    }

    @Test
    fun `an item past the first screenful is simply there`() {
        show { Item(9) }
        compose.waitForIdle()
        assertEquals(setOf(1f), seen.toSet())
    }

    @Test
    fun `with Remove animations an item is there from its first frame, however far down it is`() {
        animationScale(0f)
        show { Item(6) }
        compose.waitForIdle()
        assertEquals(setOf(1f), seen.toSet())
    }

    @Test
    fun `coming back to a screen doesn't play its entrance again`() {
        var home by mutableStateOf(true)
        show {
            val screens = rememberSaveableStateHolder()
            if (home) screens.SaveableStateProvider("home") { Item(2) } else Text("chat")
        }
        compose.waitForIdle()
        scenario!!.onActivity { home = false }
        compose.waitForIdle()
        seen.clear()
        scenario!!.onActivity { home = true }
        compose.waitForIdle()
        compose.onNodeWithText("item 2").assertExists()
        assertEquals(setOf(1f), seen.toSet())
    }

    @Test
    fun `with Remove animations a closed sheet is gone at once`() {
        animationScale(0f)
        var open by mutableStateOf(true)
        show {
            SheetWhen(open) { LocusSheet(title = "Rename", onDismiss = { open = false }) { Button(onClick = { open = false }) { Text("Save") } } }
        }
        compose.waitForIdle()
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog.isShowing)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Save").performClick()
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        assertFalse(dialog.isShowing)
    }

    @Test
    fun `with Remove animations a page opens and goes back at once`() {
        animationScale(0f)
        var page by mutableStateOf("home")
        show {
            val pages = rememberPredictivePages(page, "home".takeIf { page != "home" }) { page = "home" }
            PredictivePages(pages, page, depth = { if (it == "home") 0 else 1 }) { p -> LocusScreen(p) { Text("on $p") } }
        }
        compose.waitForIdle()
        for (to in listOf("all", "home", "all")) {
            scenario!!.onActivity { page = to }
            compose.waitForIdle()
            compose.onNodeWithText("on $to").assertIsDisplayed()
            compose.onAllNodesWithText("on", substring = true).assertCountEquals(1)
        }
    }
}
