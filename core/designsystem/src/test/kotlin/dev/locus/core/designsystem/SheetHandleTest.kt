package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.screenshot.A11yRules
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A sheet's drag handle (SheetHandle, #734): one TalkBack stop with a label, at least 48dp, that closes the
 * sheet the way Back does: at once, after asking while there is unsaved text, and not at all while it's held open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class SheetHandleTest {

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

    private fun showSheet(dismissible: Boolean = true, unsaved: Boolean = false, onDismiss: () -> Unit = {}) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    LocusSheet(title = "New task", onDismiss = onDismiss, dismissible = dismissible, unsavedChanges = unsaved) { Text("Every morning") }
                }
            }
        }
        compose.waitForIdle()
    }

    private val handle = hasContentDescription(HANDLE)

    @Test
    fun `the handle is one labelled 48dp stop and the sheet has nothing for the guard to flag`() {
        showSheet()
        val nodes = compose.onAllNodes(handle).fetchSemanticsNodes()
        assertEquals(1, nodes.size, "one stop, not a handle inside a wrapper")
        val node = nodes.single()
        assertTrue(SemanticsActions.OnClick in node.config && SemanticsActions.Dismiss in node.config, "a tap and TalkBack's Close")
        val density = node.layoutInfo.density.density
        assertTrue(node.size.width >= 48 * density && node.size.height >= 48 * density, "48dp square: ${node.size}")
        assertEquals(emptyList(), A11yRules.inspect("sheet", root(node)).map { "${it.rule}: ${it.detail}" })
    }

    @Test
    fun `closing from the handle closes the sheet`() {
        var dismissed = 0
        showSheet { dismissed++ }
        compose.onNode(handle).performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun `a tap on the handle of a form with unsaved text asks first`() {
        var dismissed = 0
        showSheet(unsaved = true) { dismissed++ }
        compose.onNode(handle).performClick()
        compose.waitForIdle()
        assertEquals(0, dismissed, "nothing is thrown away yet")
        compose.onNode(hasText("Discard your changes?"), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun `a sheet held open has a handle that only draws`() {
        showSheet(dismissible = false)
        assertEquals(0, compose.onAllNodes(handle).fetchSemanticsNodes().size, "no stop offering a Close that does nothing")
    }

    private fun root(node: SemanticsNode): SemanticsNode = generateSequence(node) { it.parent }.last()

    private companion object {
        const val HANDLE = "Drag handle"
    }
}
