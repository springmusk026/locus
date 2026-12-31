package dev.locus.feature.chat

import dev.locus.core.designsystem.UiText
import dev.locus.core.model.AppSettings
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.SshHost
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Rule
import org.junit.Test

/** The project editor and list (docs/design/projects.md). */
class ProjectsViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun TestScope.graph() = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))

    private fun TestScope.editor(g: TestGraph, id: String?) =
        host.add(ProjectEditorViewModel(id, g.projects, g.settingsRepository, g.tools, g.library, g.remote))

    /** Waits until the editor has loaded the project and its permissions, as the screen does before showing them. */
    private suspend fun ProjectEditorViewModel.loaded() = apply { state.first { !it.loading && it.tools.isNotEmpty() } }

    @Test
    fun `creating a project makes its folder and saves its instructions`() = runTest {
        val g = graph()
        val vm = editor(g, null).loaded()
        vm.setName("Garden")
        vm.setInstructions("Use metric units.")
        vm.setMemoryScope(MemoryScope.PROJECT_ONLY)
        var saved: String? = null
        vm.save { saved = it }.join()
        val project = assertNotNull(g.projects.get(saved))
        assertEquals("projects/garden", project.folder)
        assertEquals(MemoryScope.PROJECT_ONLY, project.memoryScope)
        assertEquals("Use metric units.", g.projects.instructions(project.id))
        assertTrue(File(g.workspace.base, "projects/garden").isDirectory)
    }

    @Test
    fun `typed edits count as unsaved until Save, while permissions save on their own (#554)`() = runTest {
        val g = graph()
        val vm = editor(g, null).loaded()
        assertFalse(vm.state.value.unsaved)
        vm.setName("Garden")
        vm.setInstructions("Use metric units.")
        assertTrue(vm.state.value.unsaved)
        var saved: String? = null
        vm.save { saved = it }.join()
        assertNotNull(saved)
        assertFalse(vm.state.value.unsaved)

        // Reopened: what was saved is the starting point; a permission change isn't a typed edit.
        val again = editor(g, saved).loaded()
        assertFalse(again.state.value.unsaved)
        again.setToolPolicy("run_command", dev.locus.core.model.ToolPolicy.DENY).join()
        assertFalse(again.state.value.unsaved)
        again.setInstructions("Use metric units. Water on Sundays.")
        assertTrue(again.state.value.unsaved)
        again.setInstructions("Use metric units.")
        assertFalse(again.state.value.unsaved)
    }

    @Test
    fun `a bad folder or a missing name is refused`() = runTest {
        val g = graph()
        val vm = editor(g, null).loaded()
        vm.save { }.join()
        assertEquals(UiText.Res(R.string.chat_projecteditor_error_name), vm.state.value.error)
        vm.setName("X")
        vm.setFolder("../escape")
        vm.save { }.join()
        assertEquals(UiText.Res(R.string.chat_projecteditor_error_folder), vm.state.value.error)
        assertTrue(g.projects.allOnce().isEmpty())
    }

    @Test
    fun `a folder another project already uses is refused in its own words`() = runTest {
        val g = graph()
        val first = editor(g, null).loaded()
        first.setName("Garden")
        first.save { }.join()
        val second = editor(g, null).loaded()
        second.setName("Garden again")
        second.setFolder("projects/garden")
        second.save { }.join()
        assertEquals(UiText.Res(R.string.chat_projecteditor_error_taken), second.state.value.error)
        assertEquals(1, g.projects.allOnce().size)
    }

    @Test
    fun `a machine's folder problem is told apart from other failures`() {
        assertTrue(saysNotWritable("~/locus is not writable by basanta."))
        assertTrue(saysNotWritable("Folder NOT WRITABLE"))
        assertTrue(!saysNotWritable("Connection refused"))
        assertTrue(!saysNotWritable(null))
    }

    @Test
    fun `Allow only applies once confirmed as a widening`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("Garden"))
        val vm = editor(g, project.id).loaded()
        vm.setToolPolicy("run_command", ToolPolicy.ALLOW).join()
        assertNull(g.projects.policy(project.id).toolPolicies["run_command"])
        vm.setToolPolicy("run_command", ToolPolicy.ALLOW, widen = true).join()
        val policy = g.projects.policy(project.id)
        assertEquals(ToolPolicy.ALLOW, policy.toolPolicies["run_command"])
        assertTrue("run_command" in policy.widened)
        assertEquals(ToolPolicy.ALLOW, vm.state.value.tools.single { it.name == "run_command" }.effective)
        // Narrowing again drops the widening.
        vm.setToolPolicy("run_command", ToolPolicy.DENY).join()
        assertEquals(setOf<String>(), g.projects.policy(project.id).widened)
        assertEquals(ToolPolicy.DENY, vm.state.value.tools.single { it.name == "run_command" }.effective)
    }

    @Test
    fun `in a project on an SSH machine, routed tools show what really applies there and why`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("Garden"))
        // Autonomous allows run_command for the phone; on the project's machine it asks as ssh_exec does (#574).
        g.settingsRepository.setToolPolicy("run_command", ToolPolicy.ALLOW)
        g.settingsRepository.setProjectRemote(project.id, dev.locus.core.model.ProjectRemote("h1", "/home/me/locus/garden"))
        val vm = editor(g, project.id).loaded()
        val run = vm.state.first { s -> s.tools.any { it.machineTool != null } }.tools.single { it.name == "run_command" }
        assertEquals(ToolPolicy.ALLOW, run.global)
        assertEquals(ToolPolicy.ASK, run.effective)
        assertEquals("ssh_exec", run.machineTool)
        assertNull(vm.state.value.tools.single { it.name == "read_file" }.machineTool)
        // Unlinked: back to the phone's own setting.
        g.settingsRepository.setProjectRemote(project.id, null)
        val unlinked = vm.state.first { s -> s.tools.none { it.machineTool != null } }.tools.single { it.name == "run_command" }
        assertEquals(ToolPolicy.ALLOW, unlinked.effective)
    }

    @Test
    fun `choosing where a new project runs saves it first, then opens the choice`() = runTest {
        val g = graph()
        g.settingsRepository.saveSshHost(SshHost("h1", "build", "10.0.0.5", user = "me", fingerprint = "SHA256:abc"), null, null, null)
        g.settingsRepository.saveSshHost(SshHost("h2", "unconfirmed", "10.0.0.6", user = "me"), null, null, null)
        val vm = editor(g, null).loaded()
        vm.setName("Garden")

        vm.openRemoteSheet()
        val state = vm.state.first { it.remoteSheet == RemoteSheetStep.Choose }

        // Saved, so its folder exists to copy; the editor is now on that project.
        val project = g.projects.allOnce().single()
        assertEquals("projects/garden", project.folder)
        assertEquals(project.id, state.project?.id)
        assertTrue(!state.isNew && !state.savingForRemote)
        // Only machines with a confirmed host key can be chosen.
        assertEquals(listOf("build"), state.remoteHosts.map { it.alias })
        // Save afterwards updates that project rather than making a second one.
        vm.setInstructions("Use metric units.")
        var saved: String? = null
        vm.save { saved = it }.join()
        assertEquals(project.id, saved)
        assertEquals(1, g.projects.allOnce().size)
        assertEquals("Use metric units.", g.projects.instructions(project.id))
    }

    @Test
    fun `a new project that can't be saved says why and opens nothing`() = runTest {
        val g = graph()
        val vm = editor(g, null).loaded()
        vm.openRemoteSheet()
        val state = vm.state.first { it.error != null }
        assertEquals(UiText.Res(R.string.chat_projecteditor_error_name), state.error)
        assertNull(state.remoteSheet)
        assertTrue(state.isNew && !state.savingForRemote)
        assertTrue(g.projects.allOnce().isEmpty())
    }

    @Test
    fun `the list counts a project's chats and new chats start inside it`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("Garden"))
        val vm = host.add(ProjectsViewModel(g.projects, g.conversations, g.settingsRepository))
        backgroundScope.launch { vm.rows.collect {} }
        var opened: String? = null
        vm.newChat(project.id) { opened = it }.join()
        val chat = assertNotNull(g.conversations.get(opened!!))
        assertEquals(project.id, chat.projectId)
        g.conversations.appendUserMessage(chat.id, "hello")
        val row = vm.rows.first { r -> r?.singleOrNull()?.chats == 1 }!!.single()
        assertEquals("Garden", row.project.name)
    }

    @Test
    fun `a project's page knows which of its chats waits for the user`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("Garden"))
        val vm = host.add(ProjectsViewModel(g.projects, g.conversations, g.settingsRepository, runner = g.runner))
        backgroundScope.launch { vm.runs.collect {} }
        val chat = g.conversations.create(null, project.id)
        g.script(ScriptedProvider.toolCall("call-1", "run_command", """{"command":"npm test"}"""), ScriptedProvider.text("Done."))
        g.runner.send(chat.id, "test it")
        assertTrue(vm.runs.first { it[chat.id]?.approval == true }.getValue(chat.id).running)
    }
}
