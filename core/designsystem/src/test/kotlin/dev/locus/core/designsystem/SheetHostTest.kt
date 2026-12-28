package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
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
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Sheets shown with [SheetFor], [SheetWhen] and [SheetPages] slide away whatever closes them (docs/design/design-system.md,
 * "How a sheet comes and goes"): a button that sets its caller's state to null included, which used to drop it in one frame.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class SheetHostTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        target = null
        saved = 0
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false, content = content) } }
        compose.waitForIdle()
    }

    private fun setTarget(value: String?) = scenario!!.onActivity { target = value }

    private fun open(value: String): ComponentDialog {
        setTarget(value)
        compose.waitForIdle()
        return ShadowDialog.getLatestDialog() as ComponentDialog
    }

    private fun frames(count: Int = 1) = repeat(count) { compose.mainClock.advanceTimeByFrame() }

    @Composable
    private fun RenameSheet(name: String) {
        LocusSheet(title = "Rename $name", onDismiss = { target = null }) {
            var text by rememberSaveable { mutableStateOf("") }
            TextField(text, { text = it })
            Button(onClick = { saved++; target = null }) { Text("Save") }
        }
    }

    private fun saveTop(): Float = compose.onNodeWithTag(TAG, useUnmergedTree = true).getUnclippedBoundsInRoot().top.value

    @Test
    fun `a sheet closed by its own button slides away, and what the button does isn't held back`() {
        show {
            SheetFor(target) { name ->
                LocusSheet(title = name, onDismiss = { target = null }) {
                    Text("Body", Modifier.testTag(TAG))
                    Button(onClick = { saved++; target = null }) { Text("Save") }
                }
            }
        }
        val dialog = open("Chat")
        val at = saveTop()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Save").performClick()
        frames(3)
        assertEquals(1, saved, "saved with the tap, not when the sheet has gone")
        assertTrue(dialog.isShowing, "still on screen")
        val path = (0 until 60).mapNotNull {
            frames()
            if (dialog.isShowing) saveTop() else null
        }
        assertTrue(path.any { it > at + 50f }, "it moved down from $at: $path")
        assertTrue(path.zipWithNext { a, b -> b >= a }.all { it }, "and only down: $path")
        assertFalse(dialog.isShowing, "then its window is gone: a hidden one would still take every tap")
    }

    @Test
    fun `a leaving sheet takes no second tap, and hands the keyboard and Back to the screen at once`() {
        show { SheetFor(target) { RenameSheet(it) } }
        val dialog = open("Chat")
        compose.mainClock.autoAdvance = false
        val button = compose.onNodeWithText("Save")
        val spot = button.getUnclippedBoundsInRoot()
        button.performClick()
        frames(3)
        assertTrue(dialog.isShowing)
        assertTrue(compose.onAllNodesWithText("Save").fetchSemanticsNodes().isEmpty(), "TalkBack finds nothing in a leaving sheet")
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.IsDialog)).performTouchInput {
            down(androidx.compose.ui.geometry.Offset((spot.left.value + spot.right.value) / 2, (spot.top.value + spot.bottom.value) / 2))
            up()
        }
        frames(2)
        assertEquals(1, saved)
        assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
    }

    @Test
    fun `a value that comes back while the sheet leaves is a new sheet with nothing left over`() {
        show { SheetFor(target) { RenameSheet(it) } }
        open("Chat A")
        compose.onNode(hasSetTextAction()).performTextInput("typed for A")
        compose.mainClock.autoAdvance = false
        setTarget(null)
        frames(3)
        compose.mainClock.autoAdvance = true
        val second = open("Chat B")
        assertTrue(second.isShowing)
        compose.onNodeWithText("Rename Chat B").assertExists()
        assertTrue(compose.onAllNodesWithText("typed for A").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertFalse(second.isShowing)
        assertEquals(1, saved)
    }

    @Test
    fun `Back closes a hosted sheet as before, once`() {
        var dismissed = 0
        show { SheetFor(target) { LocusSheet(title = it, onDismiss = { dismissed++; target = null }) { Text("Body") } } }
        val dialog = open("Chat")
        scenario!!.onActivity { dialog.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, dismissed)
        assertFalse(dialog.isShowing)
    }

    @Test
    fun `an unsaved form closed by its own Save leaves without asking`() {
        show {
            SheetFor(target) {
                LocusSheet(title = it, onDismiss = { target = null }, action = "Save", onAction = { target = null }, unsavedChanges = true) { Text("Body") }
            }
        }
        val dialog = open("Task")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertFalse(dialog.isShowing)
        assertTrue(compose.onAllNodesWithText("Discard your changes?").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `Discard closes the question and the form under it`() {
        show { SheetFor(target) { LocusSheet(title = it, onDismiss = { target = null }, unsavedChanges = true) { Text("Body") } } }
        val dialog = open("Task")
        scenario!!.onActivity { dialog.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        val question = ShadowDialog.getLatestDialog()
        assertTrue(question !== dialog && question.isShowing)
        compose.onNode(hasText("Discard"), useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertFalse(question.isShowing)
        assertFalse(dialog.isShowing)
        assertEquals(null, target)
    }

    @Test
    fun `what was typed in an open sheet survives a rotation`() {
        var open = false
        val content: @Composable () -> Unit = {
            LocusTheme(darkTheme = false) {
                // Reopened once before the rotation, so the sheet isn't the first one of its host.
                SheetFor(target) { RenameSheet(it) }
            }
        }
        show { SheetFor(target) { RenameSheet(it) } }
        scenario!!.onActivity { it.setContent(content = content) }
        open("Chat")
        setTarget(null)
        compose.waitForIdle()
        open("Chat")
        compose.onNode(hasSetTextAction()).performTextInput("half a name")
        compose.waitForIdle()
        scenario!!.recreate()
        scenario!!.onActivity { it.setContent(content = content); open = true }
        compose.waitForIdle()
        assertTrue(open)
        compose.onNodeWithText("half a name").assertExists()
    }

    @Test
    fun `a host whose content shows no sheet lets go of its value`() {
        var shown = 0
        show { SheetFor(target) { shown++; Text("no sheet for $it") } }
        setTarget("Chat")
        compose.waitForIdle()
        compose.onNodeWithText("no sheet for Chat").assertExists()
        setTarget(null)
        compose.waitForIdle()
        compose.onNodeWithText("no sheet for Chat").assertDoesNotExist()
    }

    private enum class Step { More, Mode }

    private var step by mutableStateOf<Step?>(null)
    private var dismissedMode = 0

    @Composable
    private fun Pages() {
        SheetPages(step) {
            when (it) {
                Step.More -> LocusSheet(title = "Options", onDismiss = { step = null }) { Button(onClick = { step = Step.Mode }) { Text("Mode row") } }
                Step.Mode -> LocusSheet(title = "Mode", onDismiss = { dismissedMode++; step = null }) { repeat(8) { i -> Text("Mode $i") } }
            }
        }
    }

    @Test
    fun `one sheet leading to another swaps what's in it, in the same window`() {
        show { Pages() }
        scenario!!.onActivity { step = Step.More }
        compose.waitForIdle()
        val window = ShadowDialog.getLatestDialog() as ComponentDialog
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Mode row").performClick()
        frames(4)
        compose.onNodeWithText("Mode 0").assertExists()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertSame(window, ShadowDialog.getLatestDialog())
        assertTrue(window.isShowing)
        compose.onNodeWithText("Mode 7").assertExists()
        compose.onNodeWithText("Options").assertDoesNotExist()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Mode")).assertExists()
        // Back goes the way of the page that shows.
        scenario!!.onActivity { window.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, dismissedMode)
        assertFalse(window.isShowing)
    }

    private companion object {
        const val TAG = "tag"

        // Outside the activity, as a view model's state is.
        var target by mutableStateOf<String?>(null)
        var saved = 0
    }
}
