package dev.locus.feature.tasks

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.data.tasks.ScheduleState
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

/** The task list on screen: a failed task's two buttons, what a row says, and that opening one still has everything. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
class TaskListUiTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val opened = mutableListOf<String>()

    @After
    fun tearDown() {
        scenario?.close()
        scope.cancel()
    }

    private fun show(g: TestGraph) {
        val vm = main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
        runBlocking { withTimeout(10_000) { vm.uiState.first { it is TasksUiState.Ready && it.tasks.isNotEmpty() } } }
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { TasksRoute(onBack = {}, onOpenChat = { chat -> opened += chat }, viewModel = vm) } }
        }
        compose.waitForIdle()
    }

    private fun failed(reason: String): Pair<TestGraph, String> {
        val g = TestGraph(scope)
        val id = runBlocking { g.tasks.create("Backup watch", "Check the backups.", 360).also { g.tasks.recordRun(it, "run-1", reason, TaskRunOutcome.FAILED) } }
        return g to id
    }

    @Test
    fun `a failed task says when and why, and offers its run and another try`() {
        val (g, id) = failed("Failed: The server refused the connection.")
        show(g)
        compose.onNodeWithText("Backup watch", useUnmergedTree = true).assertExists()
        compose.onNode(hasText("Failed", substring = true) and hasStateDescription("Collapsed")).assertExists()
        compose.onNode(hasText("The server refused the connection.", substring = true) and hasClickAction()).assertExists()
        compose.onNodeWithText("Open the run").performClick()
        assertEquals(listOf("run-1"), opened)
        compose.onNodeWithText("Run again").performClick()
        compose.waitForIdle()
        assertEquals(listOf(id), g.taskWork.runNowCalls.toList())
    }

    @Test
    fun `a failed task that needs a setting first links to it`() {
        show(failed("Failed: OpenAI has no API key. Add it in Settings → Models.").first)
        compose.onNodeWithText("OpenAI has no API key. Add it in Settings → Models.", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("Run again").assertCountEquals(1)
        compose.onAllNodesWithText("Open the run").assertCountEquals(1)
    }

    @Test
    fun `of several failed tasks only the latest shows its buttons, the others when opened, and none twice`() {
        val (g, _) = failed("Failed: The disk is full.")
        val older = runBlocking {
            g.tasks.create("Issue triage", "Sort the issues.", 360).also {
                g.tasks.recordRun(it, "run-0", "Failed: The page didn't load.", TaskRunOutcome.FAILED)
                g.database.scheduledTaskDao.upsert(g.database.scheduledTaskDao.get(it)!!.copy(lastRunAt = 1))
            }
        }
        show(g)
        compose.onAllNodesWithText("Run again").assertCountEquals(1)
        compose.onNodeWithText("The page didn't load.", useUnmergedTree = true).assertExists()
        compose.onNode(hasText("Issue triage") and hasClickAction()).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Run again").assertCountEquals(2)
        listOf("Open last run", "Run now").forEach { compose.onAllNodesWithText(it).assertCountEquals(0) }
        listOf("Edit", "Duplicate", "Delete").forEach { compose.onAllNodesWithText(it).assertCountEquals(1) }
        compose.onAllNodesWithText("Run again")[1].performClick()
        compose.waitForIdle()
        assertEquals(listOf(older), g.taskWork.runNowCalls.toList())
    }

    @Test
    fun `a row says when it runs next and what it last found, and opens to the rest`() {
        val g = TestGraph(scope)
        runBlocking {
            val id = g.tasks.create("Weather", "Will it rain in Kathmandu?", 360)
            g.tasks.recordRun(id, "run-1", "**Dry** all week.\nNo umbrella needed.", TaskRunOutcome.DONE)
            g.taskWork.setSchedule(id, ScheduleState(nextAt = System.currentTimeMillis() + 5 * 3_600_000L))
        }
        show(g)
        compose.onNode(hasText("Coming up") and isHeading()).assertExists()
        compose.onNode(hasText("In about 5 hours") and hasText("Dry all week.")).assertExists()
        compose.onAllNodesWithText("Will it rain in Kathmandu?").assertCountEquals(0)
        compose.onNode(hasText("Weather") and hasClickAction()).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Weather") and hasStateDescription("Expanded")).assertExists()
        listOf("Will it rain in Kathmandu?", "Last result", "Open last run", "Run now", "Edit", "Duplicate", "Delete").forEach { compose.onNodeWithText(it, useUnmergedTree = true).assertExists(it) }
    }

    @Test
    fun `a running task moves to its own group, and the button in its details waits`() {
        val g = TestGraph(scope)
        runBlocking { g.taskWork.setRunNow(g.tasks.create("Weather", "Will it rain?", 360), RunNowStatus.QUEUED) }
        show(g)
        compose.onNode(hasText("Waiting to run") and isHeading()).assertExists()
        compose.onAllNodesWithText("Coming up").assertCountEquals(0)
        compose.onNodeWithText("New task").assertExists()
        compose.onNodeWithText("1 of 1 on").assertExists()
    }
}
