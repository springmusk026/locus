package dev.locus.feature.library

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextDirection
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.WorkflowRepository
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.Workflow
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A saved workflow written in Arabic, opened in an English app (#974). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h1200dp-mdpi")
class ArabicWorkflowTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `an open workflow's goal and steps in Arabic read right to left, an English step left to right`() {
        val goal = "اقرأ الفواتير (كلها) واكتب ملخصا."
        val workflow = Workflow(id = "invoices", name = "Invoices", description = "Monthly", goal = goal, steps = listOf("افتح المجلد (الفواتير).", "Write summary.md"))
        val g = TestGraph(scope)
        val repository = WorkflowRepository(g.home, g.helper, g.conversations, g.receipts, g.changes, g.settingsRepository, g.runner, g.tasks, g.io)
        runBlocking { repository.save(workflow, null) }
        val vm = main.own(LibraryWorkflowsViewModel(repository, g.projects))
        runBlocking { withTimeout(10_000) { vm.all.first { all -> all.any { it.workflow.name == "Invoices" } } } }
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.setContent { LocusTheme(darkTheme = false) { Column(Modifier.verticalScroll(rememberScrollState())) { WorkflowsCard(vm, onOpenChat = {}) } } }
            }
            compose.onNode(hasText("Invoices") and hasClickAction()).performClick()
            compose.waitForIdle()
            for (arabic in listOf(goal, "1. افتح المجلد (الفواتير).")) {
                val shown = node(arabic)
                // The style, not the paragraph: this layout is made again without the direction an unset one is drawn with.
                assertEquals(TextDirection.Content, shown.layout().layoutInput.style.textDirection)
                assertTrue(shown.boundsInRoot.left + shown.layout().getLineRight(0) > 300f, "$arabic at the right: ${shown.boundsInRoot}")
            }
            val english = node("2. Write summary.md")
            assertTrue(english.boundsInRoot.left + english.layout().getLineLeft(0) < 100f, "at the left: ${english.boundsInRoot}")
        }
    }

    private fun node(text: String): SemanticsNode = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()

    private fun SemanticsNode.layout(): TextLayoutResult =
        mutableListOf<TextLayoutResult>().also { config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
}
