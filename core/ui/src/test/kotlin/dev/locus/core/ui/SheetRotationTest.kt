package dev.locus.core.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import dev.locus.core.agent.prompt.PromptField
import dev.locus.core.agent.workflow.ResearchWorkflow
import dev.locus.core.model.SavedPrompt
import dev.locus.core.model.SavedWorkflow
import dev.locus.core.model.Workflow
import dev.locus.core.model.WorkflowParam
import dev.locus.core.model.WorkflowParamType
import dev.locus.core.screenshot.ScreenText
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.recreateAfter
import dev.locus.core.screenshot.screenAfter
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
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

    private val report = Workflow(
        id = "report", name = "Report", goal = "Write a report",
        parameters = listOf(
            WorkflowParam(name = "topic", required = true),
            WorkflowParam(name = "drafts", type = WorkflowParamType.BOOLEAN),
            WorkflowParam(name = "tone", type = WorkflowParamType.CHOICE, options = listOf("plain", "formal")),
        ),
    )

    @Test
    fun `a workflow's run sheet keeps what's filled in when the phone turns`() {
        val (before, after) = recreateAfter(listOf(Step.Type("Water use in the garden", 0))) {
            RunWorkflowSheet(SavedWorkflow(report), error = null, lacksTools = false, onRun = { _, _ -> }, onDismiss = {})
        }
        assertTrue(before.shows("Water use in the garden"), before.texts.toString())
        assertTrue(after.shows("Water use in the garden"), after.texts.toString())
    }

    @Test
    fun `research and a saved prompt's form keep what's filled in when the phone turns`() {
        val question = "How do bees find their way home?"
        val (_, research) = recreateAfter(listOf(Step.Type(question, 0))) { RunWorkflowSheet(SavedWorkflow(ResearchWorkflow.workflow, builtIn = true), error = null, lacksTools = false, onRun = { _, _ -> }, onDismiss = {}) }
        assertTrue(research.shows(question), research.texts.toString())
        val (_, prompt) = recreateAfter(listOf(Step.Type("Aunt Mia", 0))) {
            PromptFormSheet("letter", "Letter", listOf(PromptField("Who", null)), askClipboard = false, askSelection = false, onInsert = {}, onDismiss = {})
        }
        assertTrue(prompt.shows("Aunt Mia"), prompt.texts.toString())
    }

    /** [first] until the activity is made again, then [second] in its place: another form opened after Android closed Locus. */
    private fun replacedAfter(typed: String, first: @Composable () -> Unit, second: @Composable () -> Unit): Pair<ScreenText, ScreenText> {
        var before: Any? = null
        return recreateAfter(listOf(Step.Type(typed, 0))) {
            val here = LocalActivity.current
            if (before == null) before = here
            (if (here === before) first else second)()
        }
    }

    @Test
    fun `another workflow's or prompt's form doesn't take what was filled in in the one before`() {
        val form: (Workflow) -> (@Composable () -> Unit) = { w -> { RunWorkflowSheet(SavedWorkflow(w), error = null, lacksTools = false, onRun = { _, _ -> }, onDismiss = {}) } }
        val (before, after) = replacedAfter("Water use in the garden", form(report), form(report.copy(id = "minutes", name = "Minutes")))
        assertTrue(before.shows("Water use in the garden"), before.texts.toString())
        assertTrue(after.shows("Minutes") && !after.shows("Water use in the garden"), after.texts.toString())

        val prompt: (String, String) -> (@Composable () -> Unit) = { id, name ->
            { PromptFormSheet(id, name, listOf(PromptField("Who", null)), askClipboard = false, askSelection = false, onInsert = {}, onDismiss = {}) }
        }
        val (letter, card) = replacedAfter("Aunt Mia", prompt("letter", "Letter"), prompt("card", "Birthday card"))
        assertTrue(letter.shows("Aunt Mia"), letter.texts.toString())
        assertTrue(card.shows("Birthday card") && !card.shows("Aunt Mia"), card.texts.toString())
    }

    @Test
    fun `what a switch and a short choice show is what a run gets`() {
        assertEquals(mapOf("topic" to "", "drafts" to "false", "tone" to "plain"), startValues(report.parameters))
        assertEquals("formal", startValues(report.parameters, mapOf("tone" to "formal"))["tone"])
    }

    @Test
    fun `a choice's options can be typed with commas, and a new input takes a free name`() {
        val choice = Workflow(id = "w", name = "W", goal = "g", parameters = listOf(WorkflowParam(name = "input_2", type = WorkflowParamType.CHOICE)))
        val fields = listOf("r", "red", "red,", "red, ", "red, b", "red, blue")
        val sheet: @androidx.compose.runtime.Composable () -> Unit = {
            WorkflowEditorSheet(WorkflowDraftState.Ready(choice, projectId = null), projectName = null, onSave = { _, _, _ -> }, onDismiss = {})
        }
        val field = 4
        fields.forEach { typed ->
            val shown = screenAfter(listOf(Step.Type(typed, field)), sheet)
            assertTrue(shown.texts.any { it == typed }, "$typed: ${shown.texts}")
        }
        val added = screenAfter(listOf(Step.Tap("Add an input"), Step.Tap("Add an input")), sheet)
        assertTrue(added.shows("input_1") && added.shows("input_3"), added.texts.toString())
    }

    @Test
    fun `a choice's options are told apart by an Arabic comma too`() {
        assertEquals(listOf("أحمر", "أزرق", "red"), optionsIn("أحمر، أزرق،, red ,"))
    }
}
