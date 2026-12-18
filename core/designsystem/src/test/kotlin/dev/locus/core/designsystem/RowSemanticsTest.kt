package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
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
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What TalkBack gets from the shared rows: a choice row is one stop with its name, role and state; an
 * expandable row's header alone toggles, says whether it's open, and leaves the opened content apart;
 * section and sheet titles are headings; a chart's bars can be stepped through without a tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class RowSemanticsTest {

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

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    private val clickable = SemanticsMatcher("has a click action") { SemanticsActions.OnClick in it.config }

    @Test
    fun `a radio row is one named stop with the radio role and its state`() {
        show {
            var picked by remember { mutableStateOf("Fast") }
            Column {
                RadioRow("Fast", selected = picked == "Fast", onSelect = { picked = "Fast" })
                RadioRow("Careful", selected = picked == "Careful", onSelect = { picked = "Careful" }, controlAtStart = true)
            }
        }
        // One stop per option, never a second unnamed one for the radio button.
        compose.onAllNodes(clickable).assertCountEquals(2)
        val careful = compose.onNodeWithText("Careful", useUnmergedTree = false).fetchSemanticsNode()
        assertEquals(Role.RadioButton, careful.config.getOrNull(SemanticsProperties.Role))
        assertEquals(false, careful.config.getOrNull(SemanticsProperties.Selected))
        compose.onNodeWithText("Careful").performClick()
        compose.waitForIdle()
        assertEquals(true, compose.onNodeWithText("Careful").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
        assertEquals(false, compose.onNodeWithText("Fast").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
    }

    @Test
    fun `a check row is one named stop with the checkbox role and its state`() {
        show {
            var on by remember { mutableStateOf(false) }
            CheckRow("Use the saved key", checked = on, onCheckedChange = { on = it })
        }
        compose.onAllNodes(clickable).assertCountEquals(1)
        val row = compose.onNodeWithText("Use the saved key")
        assertEquals(Role.Checkbox, row.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        assertEquals(ToggleableState.Off, row.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState))
        row.performClick()
        compose.waitForIdle()
        assertEquals(ToggleableState.On, row.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState))
    }

    @Test
    fun `an expandable row's header toggles alone and the opened content stays apart`() {
        var pressed = 0
        show {
            ExpandableRow("Projects", "Two notes", LocusIcons.Add) {
                Text("The whole note text")
                TextButton(onClick = { pressed++ }) { Text("Edit") }
            }
        }
        val header = compose.onNodeWithText("Projects")
        assertEquals("Collapsed", header.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        header.performClick()
        compose.waitForIdle()
        assertEquals("Expanded", compose.onNodeWithText("Projects").fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        // The note is its own text, not merged into the header's button.
        val note = compose.onNodeWithText("The whole note text").fetchSemanticsNode()
        assertTrue(SemanticsActions.OnClick !in note.config, "the note isn't part of the header's click")
        compose.onAllNodes(hasText("Projects") and hasText("The whole note text")).assertCountEquals(0)
        // Tapping the content's own button doesn't fold the row.
        compose.onNodeWithText("Edit").performClick()
        compose.waitForIdle()
        assertEquals(1, pressed)
        compose.onAllNodesWithText("The whole note text").assertCountEquals(1)
    }

    @Test
    fun `section labels are headings`() {
        show { SectionLabel("Providers") }
        assertTrue(isHeading().matches(compose.onNodeWithText("Providers", useUnmergedTree = true).fetchSemanticsNode()))
    }

    @Test
    fun `a chart's bars can be stepped through without a tap`() {
        var selected: Int? = null
        show {
            var picked by remember { mutableStateOf<Int?>(null) }
            selected = picked
            BarChart(
                values = listOf(listOf(1f), listOf(2f), listOf(3f)),
                colors = listOf(Locus.colors.critical),
                selected = picked,
                onSelect = { picked = it },
                description = "Tokens per day",
            )
        }
        fun step(label: String) {
            val chart = compose.onNodeWithContentDescription("Tokens per day")
            val action = chart.fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == label }
            compose.runOnIdle { action.action() }
            compose.waitForIdle()
        }
        // Previous starts from the latest bar.
        step("Previous bar")
        assertEquals(2, selected)
        assertEquals("Bar 3 of 3", compose.onNodeWithContentDescription("Tokens per day").fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        step("Previous bar")
        assertEquals(1, selected)
        step("Next bar")
        assertEquals(2, selected)
        step("Clear selection")
        assertNull(selected)
        assertTrue(hasClickAction().not().matches(compose.onNodeWithContentDescription("Tokens per day").fetchSemanticsNode()))
    }
}
