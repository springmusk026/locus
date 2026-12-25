package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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
 * Back on a sheet either closes it (through onDismiss) or leaves it showing; it never hides it while the
 * caller still holds it open. A hidden sheet that stayed in composition kept its full-screen window over
 * the app and took every tap (seen on the phone after Back on the coding agents' sign-in sheet).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SheetDismissTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun showSheet(dismissible: Boolean, onDismiss: () -> Unit): ComponentDialog {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    LocusSheet(title = "Signing in", onDismiss = onDismiss, dismissible = dismissible) { Text("Waiting") }
                }
            }
        }
        compose.waitForIdle()
        return ShadowDialog.getLatestDialog() as ComponentDialog
    }

    private fun pressBack(dialog: ComponentDialog) {
        scenario!!.onActivity { dialog.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test
    fun `back on a sheet that may close asks the caller to close it`() {
        var dismissed = 0
        val dialog = showSheet(dismissible = true) { dismissed++ }
        pressBack(dialog)
        assertEquals(1, dismissed)
    }

    @Test
    fun `back on a sheet held open leaves it showing`() {
        var dismissed = 0
        val dialog = showSheet(dismissible = false) { dismissed++ }
        pressBack(dialog)
        assertEquals(0, dismissed, "the caller keeps it open, so it isn't told to close")
        assertTrue(dialog.isShowing, "and it is still on screen, not hidden over the app")
        compose.onNodeWithTextShown("Waiting")
    }

    private fun showForm(onDismiss: () -> Unit): ComponentDialog {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    LocusSheet(title = "New task", onDismiss = onDismiss, unsavedChanges = true) { Text("Every morning, summarise my inbox") }
                }
            }
        }
        compose.waitForIdle()
        return ShadowDialog.getLatestDialog() as ComponentDialog
    }

    @Test
    fun `back on a form with unsaved text asks before discarding it (#554)`() {
        var dismissed = 0
        val form = showForm { dismissed++ }
        pressBack(form)
        assertEquals(0, dismissed, "nothing is thrown away yet")
        assertTrue(form.isShowing)
        compose.onNodeWithTextShown("Discard your changes?")

        // Keep editing: the form stays as it was.
        compose.onNode(androidx.compose.ui.test.hasText("Keep editing"), useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(0, dismissed)
        compose.onNodeWithTextShown("Every morning, summarise my inbox")

        // Back again, then Discard: now it closes.
        pressBack(form)
        compose.onNode(androidx.compose.ui.test.hasText("Discard"), useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(1, dismissed)
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onNodeWithTextShown(text: String) {
        onNode(androidx.compose.ui.test.hasText(text), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun `a problem is on screen while a long form is scrolled to its end`() {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    LocusSheet(title = "Edit", onDismiss = {}, action = "Save", onAction = {}, problem = "Keys are closed") { repeat(60) { i -> Text("Line $i") } }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Line 59").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Keys are closed").assertIsDisplayed()
    }
}
