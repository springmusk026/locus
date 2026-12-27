package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.integrations.EmailForm
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.SavedPrompt
import dev.locus.core.model.Workflow
import dev.locus.core.model.WorkflowParam
import dev.locus.core.model.WorkflowParamType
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

/** Arabic typed into the sheets' fields for words reads from the right in an English app; an address and a path don't turn. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class SheetTextDirectionTest {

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
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        compose.waitForIdle()
    }

    private fun directionOf(text: String): ResolvedTextDirection {
        val out = mutableListOf<TextLayoutResult>()
        compose.onNode(hasSetTextAction() and hasText(text)).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(out)
        return out.single().getParagraphDirection(0)
    }

    private fun assertRightToLeft(vararg texts: String) = assertEquals(texts.associateWith { ResolvedTextDirection.Rtl }, texts.associateWith(::directionOf))

    @Test
    fun `a saved prompt's name and text`() {
        show { PromptEditorSheet(SavedPrompt("p", "ملخص (قصير).", "لخّص {{text}} في 3 نقاط."), error = null, onSave = {}, onDismiss = {}) }
        assertRightToLeft("ملخص (قصير).", "لخّص {{text}} في 3 نقاط.")
    }

    @Test
    fun `a workflow's words, its input's default and its options`() {
        val inputs = listOf(
            WorkflowParam(name = "topic", default = "الأخبار (اليوم)."),
            WorkflowParam(name = "tone", type = WorkflowParamType.CHOICE, options = listOf("رسمي", "ودود")),
            WorkflowParam(name = "folder", type = WorkflowParamType.PATH, default = "مشروع/src"),
        )
        val workflow = Workflow(id = "w", name = "تقرير (أسبوعي).", description = "تقرير قصير.", goal = "اكتب التقرير.", parameters = inputs)
        show { WorkflowEditorSheet(WorkflowDraftState.Ready(workflow, projectId = null), projectName = null, onSave = { _, _, _ -> }, onDismiss = {}) }
        assertRightToLeft("تقرير (أسبوعي).", "تقرير قصير.", "اكتب التقرير.", "الأخبار (اليوم).", "رسمي, ودود")
        assertEquals(ResolvedTextDirection.Ltr, directionOf("مشروع/src"))
    }

    @Test
    fun `what is filled in to run one turns by itself, a path doesn't`() {
        show {
            val values = remember { mutableStateMapOf("topic" to "الأخبار (اليوم).", "folder" to "مشروع/src") }
            Column { WorkflowInputFields(listOf(WorkflowParam(name = "topic"), WorkflowParam(name = "folder", type = WorkflowParamType.PATH)), values) }
        }
        assertRightToLeft("الأخبار (اليوم).")
        assertEquals(ResolvedTextDirection.Ltr, directionOf("مشروع/src"))
    }

    @Test
    fun `the name on the agent's email`() {
        val name = "مساعد ليلى (آلي)."
        show {
            EmailSheet(Integrations.email, hasKey = false, actions = EmailActions.None, onDismiss = {}, state = remember { EmailSheetState(EmailForm(address = "a@example.com", name = name)) })
        }
        assertRightToLeft(name)
    }
}
