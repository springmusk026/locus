package dev.locus.feature.tasks

import dev.locus.core.data.tasks.KeepRuns
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import dev.locus.core.testing.FakeCalendarReader
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Rule
import org.junit.Test

/** "Keep task run chats" on the task sheet (docs/design/scheduled-runs.md, "Run chats"): the default, another choice, and All. */
class KeepRunsScreenshots : ScreenshotTest() {

    @get:Rule
    val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() = scope.cancel()

    private fun vm() = TestGraph(scope).let { g -> main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io)) }

    private val inbox = TaskDraft(title = "Inbox check", prompt = "Anything new in my inbox that needs an answer today?", intervalMinutes = 15)

    /** Editing a task that runs every 15 minutes: it keeps the last 50 run chats, as every task does until changed. */
    @Test
    fun keepRunsDefault() {
        val vm = vm()
        snap("task-sheet-keep-runs", heightDp = 1400) { TaskSheet(inbox, "Inbox check", vm, onDismiss = {}, onSave = {}) }
        snapAfter("task-sheet-keep-runs-last-10", listOf(Step.Tap("Last 10")), heightDp = 1400, variants = Variant.phone - Variant.Font200) { TaskSheet(inbox, "Inbox check", vm, onDismiss = {}, onSave = {}) }
        // At 200% the choices are one row that opens.
        snapAfter("task-sheet-keep-runs-last-10", listOf(Step.Tap("Last 50"), Step.Tap("Last 10")), heightDp = 2600, variants = listOf(Variant.Font200)) { TaskSheet(inbox, "Inbox check", vm, onDismiss = {}, onSave = {}) }
    }

    /** All, tall enough that the choice and its line show at 200% font too. */
    @Test
    fun keepRunsAll() {
        val vm = vm()
        snap("task-sheet-keep-runs-all", heightDp = 2600) { TaskSheet(inbox.copy(keepRuns = KeepRuns.ALL), "Inbox check", vm, onDismiss = {}, onSave = {}) }
    }
}
