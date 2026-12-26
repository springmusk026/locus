package dev.locus.feature.tasks

import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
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
import java.time.Instant

/**
 * A task whose runs inherit a retiring model (docs/design/model-retirements.md): the label on its row, the warning
 * with "Switch to" when the row is opened, and the same warning in its editor; before the day and after it.
 */
class TaskRetirementScreenshots : ScreenshotTest() {

    @get:Rule
    val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() = scope.cancel()

    private val openAi = ProviderConfig("openai", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-4o")

    /** A view model over one task on OpenAI's gpt-4o, its clock at [at], once its row has the warning. */
    private fun vm(at: String, provider: ProviderConfig = openAi): Pair<TasksViewModel, TaskItem> {
        val g = TestGraph(scope)
        runBlocking {
            g.settingsRepository.saveProvider(provider, apiKey = null)
            g.tasks.create("Morning weather", "Every morning, check the weather in Kathmandu and tell me if I need an umbrella.", 1_440)
        }
        val vm = main.own(
            TasksViewModel(
                g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io,
                retirements = RetirementNotices(null) { Instant.parse(at).toEpochMilli() },
                projects = g.projects,
            ),
        )
        val ready = runBlocking { withTimeout(10_000) { vm.uiState.first { it is TasksUiState.Ready && it.tasks.single().retirement != null } } }
        return vm to (ready as TasksUiState.Ready).tasks.single()
    }

    /** Before the day: the row's label, then the row opened with the full warning. */
    @Test
    fun rowBefore() {
        val (vm, _) = vm("2027-01-13T23:59:59Z")
        snap("tasks-retirement-row") { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) }
        snapAfter("tasks-retirement-row-open", listOf(Step.Tap("Morning weather")), heightDp = 1200) { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) }
    }

    /** From the day on: switched off, on the opened row. */
    @Test
    fun rowAfter() {
        val (vm, _) = vm("2027-01-14T00:00:00Z")
        snapAfter("tasks-retirement-row-off", listOf(Step.Tap("Morning weather")), heightDp = 1200) { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) }
    }

    /** No replacement named: where to change the model, and no Switch. */
    @Test
    fun rowNoReplacement() {
        val (vm, _) = vm("2026-12-25T00:00:00Z", ProviderConfig("q", "Qwen", ApiFormat.OPENAI_CHAT, "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "qwen3.5-plus"))
        snapAfter("tasks-retirement-row-no-replacement", listOf(Step.Tap("Morning weather")), heightDp = 1200) { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) }
    }

    /** The editor of that task: the warning sits at the top of the sheet. */
    @Test
    fun editor() {
        val (vm, item) = vm("2027-01-13T23:59:59Z")
        vm.editing(item.task.id)
        runBlocking { withTimeout(10_000) { vm.editingTask.first { it?.retirement != null } } }
        val draft = TaskDraft.of(item.task)
        snap("task-sheet-retirement", heightDp = 1600) { TaskSheet(draft, item.task.title, vm, onDismiss = {}, onSave = {}) }
    }
}
