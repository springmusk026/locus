package dev.locus.feature.tasks

import dev.locus.core.agent.workflow.WorkflowPlan
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Project
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RetirementPhase
import dev.locus.core.testing.FakeCalendarReader
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A scheduled task whose runs inherit a retiring model (docs/design/model-retirements.md): the model is worked out as
 * a run's chat gets it, the row warns on both sides of the day, and only "Switch to" changes the model it inherits.
 */
class TaskRetirementTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private val openAi = ProviderConfig("openai", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-4o")

    private fun TestScope.graph() = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))

    private fun vm(g: TestGraph, at: String) = host.add(
        TasksViewModel(
            g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io,
            retirements = RetirementNotices(null) { Instant.parse(at).toEpochMilli() },
            projects = g.projects,
        ),
    )

    private suspend fun TestScope.ready(vm: TasksViewModel): TasksUiState.Ready {
        advanceUntilIdle()
        return vm.uiState.first { it is TasksUiState.Ready } as TasksUiState.Ready
    }

    /** A workflow's task whose runs start in [projectId]. */
    private fun workflowPrompt(projectId: String) =
        "Summarise the garden notes" + ModeNote.wrap(WorkflowRender.note(WorkflowPlan(id = "garden", name = "Garden", goal = "Summarise", project = projectId)))

    @Test
    fun `the day before, the row warns that the default model retires, with its replacement`() = runTest {
        try {
            val g = graph()
            g.settingsRepository.saveProvider(openAi, apiKey = null)
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = vm(g, "2027-01-13T23:59:59Z")
            vm.uiState.launchIn(backgroundScope)

            val warning = assertNotNull(ready(vm).tasks.single().retirement)
            assertEquals("gpt-4o", warning.model)
            assertEquals("gpt-6-luna", warning.status.retirement.replacement)
            assertEquals(RetirementPhase.BEFORE, warning.status.phase)
            assertFalse(warning.status.after)
            assertEquals("OpenAI", warning.providerName)
            assertNull(warning.projectName)
            assertTrue(warning.canSwitch)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `without a replacement the row warns and can't switch`() = runTest {
        try {
            val g = graph()
            val qwen = ProviderConfig("q", "Qwen", ApiFormat.OPENAI_CHAT, "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen3.5-plus")
            g.settingsRepository.saveProvider(qwen, apiKey = null)
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = vm(g, "2027-01-10T00:00:00Z")
            vm.uiState.launchIn(backgroundScope)
            val item = ready(vm).tasks.single()
            assertFalse(assertNotNull(item.retirement).canSwitch)
            vm.switchRetiredModel(item.task.id).join()
            advanceUntilIdle()
            assertEquals("qwen3.5-plus", g.settingsRepository.current().provider("q")?.model)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `from the day on, the row says it was switched off`() = runTest {
        try {
            val g = graph()
            g.settingsRepository.saveProvider(openAi, apiKey = null)
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = vm(g, "2027-01-14T00:00:00Z")
            vm.uiState.launchIn(backgroundScope)

            val warning = assertNotNull(ready(vm).tasks.single().retirement)
            assertEquals("gpt-6-luna", warning.status.retirement.replacement)
            assertEquals(RetirementPhase.AFTER, warning.status.phase)
            assertTrue(warning.status.after)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `nothing changes until the switch, which sets the default provider's model to the replacement`() = runTest {
        try {
            val g = graph()
            g.settingsRepository.saveProvider(openAi.copy(contextWindow = 128_000, maxOutputTokens = 9_000), apiKey = null)
            g.tasks.create("Weather", "Will it rain?", 60)
            val settingsBefore = g.settingsRepository.current()
            val vm = vm(g, "2027-01-14T00:00:00Z")
            vm.uiState.launchIn(backgroundScope)
            val item = ready(vm).tasks.single()
            assertNotNull(item.retirement)
            // The editor of that task shows the same warning.
            vm.editing(item.task.id)
            assertEquals(item.retirement, vm.editingTask.first { it != null }?.retirement)

            // Showing the warning, on the row and in the editor, changed nothing.
            assertEquals(settingsBefore, g.settingsRepository.current())
            assertEquals(item.task, g.tasks.tasks.first().single())

            vm.switchRetiredModel(item.task.id).join()
            advanceUntilIdle()

            val after = g.settingsRepository.current()
            assertEquals("gpt-6-luna", after.provider("openai")?.model)
            assertEquals("openai", after.defaultProviderId)
            // The window was GPT-4o's; the other settings stay.
            assertNull(after.provider("openai")?.contextWindow)
            assertEquals(9_000, after.provider("openai")?.maxOutputTokens)
            assertEquals("gpt-6-luna", inheritedModel(item.task, after, emptyList())?.model)
            // The task itself is as it was: it stores no model.
            assertEquals(item.task, g.tasks.tasks.first().single())
            assertNull(ready(vm).tasks.single().retirement)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `the same id on another host is not warned about`() = runTest {
        try {
            val g = graph()
            g.settingsRepository.saveProvider(openAi.copy(id = "router", name = "OpenRouter", baseUrl = "https://openrouter.ai/api/v1"), apiKey = null)
            g.tasks.create("Weather", "Will it rain?", 60)
            for (at in listOf("2027-01-13T23:59:59Z", "2027-01-14T00:00:00Z")) {
                val vm = vm(g, at)
                vm.uiState.launchIn(backgroundScope)
                assertNull(ready(vm).tasks.single().retirement, at)
            }
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a workflow in a project with its own model warns about that model and switches the project's`() = runTest {
        try {
            val g = graph()
            // The default provider's own model isn't retiring; the project's is.
            g.settingsRepository.saveProvider(openAi.copy(model = "gpt-6-luna"), apiKey = null)
            val project = assertNotNull(g.projects.create("Garden"))
            g.projects.update(project.copy(providerId = "openai", model = "gpt-4o"))
            g.tasks.create("Garden digest", workflowPrompt(project.id), 1_440)
            val vm = vm(g, "2027-01-13T23:59:59Z")
            vm.uiState.launchIn(backgroundScope)

            val item = ready(vm).tasks.single()
            val warning = assertNotNull(item.retirement)
            assertEquals("gpt-4o", warning.model)
            assertEquals("Garden", warning.projectName)

            vm.switchRetiredModel(item.task.id).join()
            advanceUntilIdle()

            assertEquals("gpt-6-luna", g.projects.get(project.id)?.model)
            assertEquals("openai", g.projects.get(project.id)?.providerId)
            assertEquals("gpt-6-luna", g.settingsRepository.current().provider("openai")?.model)
            assertNull(ready(vm).tasks.single().retirement)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a run inherits as its chat does`() {
        val other = ProviderConfig("other", "Other", ApiFormat.OPENAI_CHAT, "https://example.com/v1", "other-model")
        val settings = AppSettings(providers = listOf(other, openAi), defaultProviderId = "openai")
        // No project: the default provider's model.
        assertEquals(TaskModel(openAi, "gpt-4o"), inheritedModel(settings, null))
        // A project that sets no provider leaves the default; one that sets only a provider takes that provider's model.
        assertEquals(TaskModel(openAi, "gpt-4o"), inheritedModel(settings, Project("p", "P", "projects/p")))
        assertEquals(TaskModel(other, "other-model"), inheritedModel(settings, Project("p", "P", "projects/p", providerId = "other")))
        // A provider and model: the project's model, and the project is what a switch changes.
        val withModel = Project("p", "P", "projects/p", providerId = "other", model = "gpt-4o")
        assertEquals(TaskModel(other, "gpt-4o", withModel), inheritedModel(settings, withModel))
        // A gone provider falls back to the default, as AppSettings.provider does for the chat.
        assertEquals(TaskModel(openAi, "gpt-4o"), inheritedModel(settings, Project("p", "P", "projects/p", providerId = "gone")))
        // No provider at all: nothing to warn about.
        assertNull(inheritedModel(AppSettings(), null))
    }

    @Test
    fun `a provider whose address isn't confirmed is warned about without a switch`() {
        val unconfirmed = TaskModel(openAi.copy(addressUnconfirmed = true), "gpt-4o")
        val warning = assertNotNull(unconfirmed.retirement(Instant.parse("2027-01-14T00:00:00Z")))
        assertFalse(warning.canSwitch)
        assertTrue(assertNotNull(unconfirmed.copy(project = Project("p", "P", "projects/p")).retirement(Instant.parse("2027-01-14T00:00:00Z"))).canSwitch)
    }
}
