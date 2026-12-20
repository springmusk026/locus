package dev.locus.core.ui

import dev.locus.core.model.SavedPrompt
import dev.locus.core.model.Workflow
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.recreateAfter
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertTrue

/**
 * What's typed in the saved-prompt and workflow editors survives a rotation, a fold or a window resize
 * (docs/design/adaptive-ready-tier3.md, T-Config_State).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SheetRotationTest {

    @Test
    fun `a saved prompt keeps its typed text when the phone turns`() {
        val text = "Summarise this thread in three bullet points for my manager"
        val (before, after) = recreateAfter(listOf(Step.Type("Thread summary", 0), Step.Type(text, 1))) {
            PromptEditorSheet(SavedPrompt("p1", "", ""), error = null, onSave = {}, onDismiss = {})
        }
        assertTrue(before.shows(text), before.texts.toString())
        assertTrue(after.shows(text), after.texts.toString())
        assertTrue(after.shows("Thread summary"), after.texts.toString())
    }

    @Test
    fun `a workflow being reviewed keeps its typed name when the phone turns`() {
        val workflow = Workflow(id = "invoices", name = "Invoices", goal = "File this month's invoices")
        val (before, after) = recreateAfter(listOf(Step.Type("Monthly invoices for the accountant", 0))) {
            WorkflowEditorSheet(WorkflowDraftState.Ready(workflow, projectId = null), projectName = null, onSave = { _, _, _ -> }, onDismiss = {})
        }
        assertTrue(before.shows("Monthly invoices for the accountant"), before.texts.toString())
        assertTrue(after.shows("Monthly invoices for the accountant"), after.texts.toString())
    }

    @Test
    fun `a workflow being reviewed keeps an added input when the phone turns`() {
        val workflow = Workflow(id = "invoices", name = "Invoices", goal = "File this month's invoices")
        val (before, after) = recreateAfter(listOf(Step.Tap("Add an input"))) {
            WorkflowEditorSheet(WorkflowDraftState.Ready(workflow, projectId = null), projectName = null, onSave = { _, _, _ -> }, onDismiss = {})
        }
        assertTrue(before.shows("input_1"), before.texts.toString())
        assertTrue(after.shows("input_1"), after.texts.toString())
    }
}
