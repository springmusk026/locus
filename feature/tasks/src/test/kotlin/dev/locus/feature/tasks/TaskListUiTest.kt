package dev.locus.feature.tasks

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.data.tasks.ScheduleState
import dev.locus.core.data.tasks.triggers.TriggerState
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerHealth
import dev.locus.core.model.TriggerSource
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
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.TimeZone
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
    private val topic = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/backups_4f9a")

    @After
    fun tearDown() {
        scenario?.close()
        scope.cancel()
    }

    private fun model(g: TestGraph) = main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))

    private fun ready(g: TestGraph) = model(g).also { vm -> runBlocking { withTimeout(10_000) { vm.uiState.first { it is TasksUiState.Ready && it.tasks.isNotEmpty() } } } }

    private fun show(g: TestGraph, vm: TasksViewModel = ready(g)) {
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
        show(failed("Failed: OpenAI has no API key. Add it in Settings → Models and network.").first)
        compose.onNodeWithText("OpenAI has no API key. Add it in Settings → Models and network.", useUnmergedTree = true).assertExists()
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

    private fun open(title: String) {
        compose.onNode(hasText(title) and hasClickAction()).performClick()
        compose.waitForIdle()
    }

    /** What the view model says reaches the screen: its flows run beside the composition. */
    private fun waitFor(text: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun `an opened task stays open in another group, and is forgotten once deleted`() {
        val (g, id) = failed("Failed: The page didn't load.")
        show(g)
        open("Backup watch")
        g.taskWork.setRunNow(id, RunNowStatus.RUNNING)
        waitFor("Running now")
        compose.onNode(hasText("Backup watch") and hasStateDescription("Expanded")).assertExists()
        val row = runBlocking { g.database.scheduledTaskDao.get(id)!!.also { g.tasks.delete(id) } }
        waitFor("No tasks yet")
        runBlocking { g.database.scheduledTaskDao.upsert(row) }
        waitFor("Backup watch")
        compose.onNode(hasText("Backup watch") and hasStateDescription("Collapsed")).assertExists()
    }

    @Test
    fun `the question before deleting stays while its task starts to run`() {
        val (g, id) = failed("Failed: The page didn't load.")
        show(g)
        open("Backup watch")
        compose.onNodeWithText("Delete").performClick()
        compose.waitForIdle()
        g.taskWork.setRunNow(id, RunNowStatus.RUNNING)
        waitFor("Running now")
        compose.onNodeWithText("Delete “Backup watch”?").assertExists()
    }

    @Test
    @Config(qualifiers = "w360dp-h500dp-mdpi")
    fun `the list stays at its top when the first task moves to another group`() {
        val g = TestGraph(scope)
        val ids = runBlocking {
            (1..5).map { n ->
                g.tasks.create("Task $n", "Look.", 360).also {
                    g.tasks.recordRun(it, "run-$n", "Failed: The page didn't load.", TaskRunOutcome.FAILED)
                    g.database.scheduledTaskDao.upsert(g.database.scheduledTaskDao.get(it)!!.copy(lastRunAt = System.currentTimeMillis() - n * 60_000L))
                }
            }
        }
        show(g)
        compose.onNodeWithText("Task 1", useUnmergedTree = true).assertIsDisplayed()
        g.taskWork.setRunNow(ids[0], RunNowStatus.RUNNING)
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Task 2") and hasText("Run again")).fetchSemanticsNodes().isEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText("Task 2", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Run again").assertIsDisplayed()
    }

    private fun at(day: Int, hour: Int) = LocalDateTime.of(2026, 11, day, hour, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun inZone(id: String, test: () -> Unit) {
        val before = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(id))
        try {
            test()
        } finally {
            TimeZone.setDefault(before)
        }
    }

    /** A task due on the 7th at 7:00 UTC, seen from [now]. */
    private fun dueInTheMorning(now: Long): Pair<TestGraph, TasksViewModel> {
        val g = TestGraph(scope)
        runBlocking {
            val id = g.tasks.create("Weather", "Will it rain?", 1_440, firstRunMinuteOfDay = 420)
            g.taskWork.setSchedule(id, ScheduleState(nextAt = at(7, 7)))
        }
        return g to model(g).apply { clock = { now } }
    }

    @Test
    fun `when it runs next is said anew when the screen comes back`() = inZone("UTC") {
        val (g, vm) = dueInTheMorning(now = at(6, 22))
        show(g, vm)
        waitFor("Tomorrow at about 7:00")
        scenario!!.moveToState(Lifecycle.State.CREATED)
        vm.clock = { at(7, 6) }
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        waitFor("Today at about 7:00")
    }

    @Test
    fun `when it runs next follows the time zone while the screen is open`() = inZone("UTC") {
        val (g, vm) = dueInTheMorning(now = at(6, 22))
        show(g, vm)
        waitFor("Tomorrow at about 7:00")
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo")) // Android's own, before it tells the apps.
        val app = ApplicationProvider.getApplicationContext<Application>()
        val listening = shadowOf(app).registeredReceivers.filter { it.intentFilter.hasAction(Intent.ACTION_TIMEZONE_CHANGED) && it.broadcastReceiver.javaClass.name.startsWith("dev.locus.feature") }
        listening.forEach { it.broadcastReceiver.onReceive(app, Intent(Intent.ACTION_TIMEZONE_CHANGED)) }
        waitFor("Today at about 4:00")
    }

    @Test
    fun `an opened task with a failed check or no access still has its last result`() {
        val g = TestGraph(scope)
        runBlocking {
            listOf(TriggerHealth.ERROR to "Feed", TriggerHealth.NO_PERMISSION to "Calendar").forEach { (health, title) ->
                val id = g.tasks.create(title, "Look.", 60, trigger = topic)
                g.tasks.recordRun(id, "run-$title", "Three new posts.", TaskRunOutcome.DONE)
                g.tasks.setTriggerState(id, TriggerState(health = health, message = "It didn't answer.", checkedAt = System.currentTimeMillis()))
            }
        }
        show(g)
        listOf("Feed", "Calendar").forEach { open(it) }
        compose.onAllNodesWithText("Last result", useUnmergedTree = true).assertCountEquals(2)
        compose.onAllNodesWithText("Three new posts.", useUnmergedTree = true).assertCountEquals(2)
        compose.onAllNodesWithText("It didn't answer.", substring = true, useUnmergedTree = true).assertCountEquals(2)
    }

    @Test
    fun `a task whose last run failed says that its source is offline, too`() {
        val g = TestGraph(scope)
        runBlocking {
            val id = g.tasks.create("Feed", "Look.", 60, trigger = topic)
            g.tasks.recordRun(id, "run-1", "Failed: The page didn't load.", TaskRunOutcome.FAILED)
            g.tasks.setTriggerState(id, TriggerState(health = TriggerHealth.OFFLINE, message = "No connection.", checkedAt = System.currentTimeMillis()))
        }
        show(g)
        open("Feed")
        compose.onNodeWithText("The page didn't load.", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("No connection.", useUnmergedTree = true).assertExists()
    }
}
