package dev.locus.feature.tasks

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.FakeCalendarReader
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

/** A task written and answered in Arabic, opened in an English app (#974). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h1200dp-mdpi")
class ArabicTaskTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `an open task's prompt and last result in Arabic read right to left and start at the right`() {
        val prompt = "أخبرني بحالة الطقس (في لشبونة)."
        val result = "الطقس اليوم 5 درجات (بارد)."
        val g = TestGraph(scope)
        runBlocking {
            g.tasks.create("Weather", prompt, 1_440)
            g.tasks.recordRun(g.tasks.tasks.first().single().id, "run-1", result, TaskRunOutcome.DONE)
        }
        val vm = main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
        runBlocking { withTimeout(10_000) { vm.uiState.first { it is TasksUiState.Ready && it.tasks.singleOrNull()?.task?.lastSummary != null } } }
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { LocusTheme(darkTheme = false) { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) } } }
            compose.onNode(hasText("Weather") and hasClickAction()).performClick()
            compose.waitForIdle()
            listOf(prompt, result).forEach { text -> assertReadsFromTheRight(compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()) }
        }
    }

    private fun assertReadsFromTheRight(node: SemanticsNode) {
        val layout = mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
        // The style, not the paragraph: this layout is made again without the direction an unset one is drawn with.
        assertEquals(TextDirection.Content, layout.layoutInput.style.textDirection)
        assertTrue(node.boundsInRoot.left + layout.getLineRight(0) > 300f, "at the right: ${node.boundsInRoot}")
    }
}
