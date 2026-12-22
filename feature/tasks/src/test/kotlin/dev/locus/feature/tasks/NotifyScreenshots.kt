package dev.locus.feature.tasks

import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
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

/** "Notify" on the task sheet and a quiet run's "No news" on its row (docs/design/scheduled-runs.md, "Notify"). */
class NotifyScreenshots : ScreenshotTest() {

    @get:Rule
    val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() = scope.cancel()

    private fun vm(g: TestGraph = TestGraph(scope)) = main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))

    private val inbox = TaskDraft(title = "Inbox check", prompt = "Anything new in my inbox that needs an answer today?", intervalMinutes = 15)

    /** A new task: "When there's news" is picked, then Always. */
    @Test
    fun notifySheet() {
        val vm = vm()
        snap("task-sheet-notify-default", heightDp = 1600) { TaskSheet(inbox, null, vm, onDismiss = {}, onSave = {}) }
        snapAfter("task-sheet-notify-always", listOf(Step.Tap("Always")), heightDp = 1600) { TaskSheet(inbox, null, vm, onDismiss = {}, onSave = {}) }
    }

    /** Only proposals and failures, tall enough that the rows and their line show at 200% font too. */
    @Test
    fun notifyProblems() {
        val vm = vm()
        snap("task-sheet-notify-problems", heightDp = 2800) { TaskSheet(inbox.copy(notify = dev.locus.core.model.TaskNotify.PROBLEMS), "Inbox check", vm, onDismiss = {}, onSave = {}) }
    }

    /** A task whose last run had no news: its line says so, and its opened row heads the summary "No news". */
    @Test
    fun noNewsRow() {
        val g = TestGraph(scope)
        runBlocking {
            val id = g.tasks.create("Morning weather", "Every morning, check the weather in Kathmandu and tell me if I need an umbrella.", 1_440)
            g.tasks.recordRun(id, "run-1", "Dry all week, nothing to prepare for.", TaskRunOutcome.DONE, noNews = true)
        }
        val vm = vm(g)
        runBlocking { withTimeout(10_000) { vm.uiState.first { it is TasksUiState.Ready && it.tasks.size == 1 } } }
        snapAfter("tasks-no-news", steps = listOf(Step.Tap("Morning weather")), heightDp = 1000) { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) }
    }
}
