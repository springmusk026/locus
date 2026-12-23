package dev.locus.feature.chat

import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupUse
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Backup models per project and chat (#850) as the screens see them: the project editor's row, a chat's options
 * sheet (narrower than its project only, hidden where a chat uses no backups), and a staged delete with Undo, which
 * keeps the chat's choice until the delete is made.
 */
class BackupChoiceTest {
    @get:Rule val main = MainDispatcherRule()

    private val phone = ProviderConfig("d", "Phone", ApiFormat.ON_DEVICE, "", "gemma", requiresKey = false)
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config, phone), defaultProviderId = ScriptedProvider.config.id,
        fallbackModels = listOf(ModelRef(ScriptedProvider.config.id, "test-mini")),
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun TestScope.graph(s: AppSettings = settings) = TestGraph(backgroundScope, s, dispatcher = StandardTestDispatcher(testScheduler))

    private suspend fun ChatBackupViewModel.shown(until: (ChatBackupChoice?) -> Boolean): ChatBackupChoice? = choice.first(until)

    private fun TestScope.chatVm(g: TestGraph, id: String) = main.own(ChatBackupViewModel(id, g.conversations, g.settingsRepository)).also { vm ->
        backgroundScope.launch { vm.choice.collect {} }
    }

    @Test
    fun `the editor shows and saves the project's choice, and says when no backup is set up`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("Garden"))
        val vm = main.own(ProjectEditorViewModel(project.id, g.projects, g.settingsRepository, g.tools, g.library, g.remote))
        vm.state.first { !it.loading && it.tools.isNotEmpty() }
        assertEquals(BackupUse.LIST, vm.state.value.backupUse)
        assertFalse(vm.state.value.noBackups)

        vm.setBackupUse(BackupUse.SAME_PROVIDER)
        assertEquals(BackupUse.SAME_PROVIDER, vm.state.first { it.backupUse == BackupUse.SAME_PROVIDER }.backupUse)
        assertEquals(mapOf(project.id to BackupUse.SAME_PROVIDER), g.settingsRepository.current().projectBackupUse)

        // Back to the list: nothing stored.
        vm.setBackupUse(BackupUse.LIST)
        vm.state.first { it.backupUse == BackupUse.LIST }
        assertEquals(emptyMap(), g.settingsRepository.current().projectBackupUse)

        // With the list emptied, the row says so (and still works).
        g.settingsRepository.setFallbackModels(emptyList())
        assertTrue(vm.state.first { it.noBackups }.noBackups)
        vm.setBackupUse(BackupUse.NONE)
        assertEquals(BackupUse.NONE, vm.state.first { it.backupUse == BackupUse.NONE }.backupUse)
    }

    @Test
    fun `a project with no provider of its own and a new project`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("No provider"))
        assertNull(project.providerId)
        val vm = main.own(ProjectEditorViewModel(project.id, g.projects, g.settingsRepository, g.tools, g.library, g.remote))
        vm.state.first { !it.loading }
        vm.setBackupUse(BackupUse.NONE)
        vm.state.first { it.backupUse == BackupUse.NONE }

        // A project not saved yet has no id to keep a choice under: nothing is stored.
        val new = main.own(ProjectEditorViewModel(null, g.projects, g.settingsRepository, g.tools, g.library, g.remote))
        new.state.first { !it.loading }
        new.setBackupUse(BackupUse.SAME_PROVIDER)
        advanceUntilIdle()
        assertEquals(mapOf(project.id to BackupUse.NONE), g.settingsRepository.current().projectBackupUse)
    }

    @Test
    fun `a project chat follows its project by default and can only narrow it`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("Strict"))
        g.settingsRepository.setProjectBackupUse(project.id, BackupUse.SAME_PROVIDER)
        val chat = g.conversations.create(ScriptedProvider.config.id, projectId = project.id).id
        val vm = chatVm(g, chat)

        val choice = assertNotNull(vm.shown { it != null })
        assertEquals(ChatBackupChoice(own = BackupUse.LIST, project = BackupUse.SAME_PROVIDER, noBackups = false), choice)
        assertTrue(choice.allows(BackupUse.LIST), "Same as project")
        assertTrue(choice.allows(BackupUse.NONE))

        vm.set(BackupUse.NONE)
        assertEquals(BackupUse.NONE, vm.shown { it?.own == BackupUse.NONE }?.own)
        assertEquals(mapOf(chat to BackupUse.NONE), g.settingsRepository.current().chatBackupUse)

        // The project turns backups off: "Same provider only" is looser now, so it can't be picked.
        g.settingsRepository.setProjectBackupUse(project.id, BackupUse.NONE)
        val strict = assertNotNull(vm.shown { it?.project == BackupUse.NONE })
        assertFalse(strict.allows(BackupUse.SAME_PROVIDER))
        vm.set(BackupUse.SAME_PROVIDER)
        advanceUntilIdle()
        assertEquals(mapOf(chat to BackupUse.NONE), g.settingsRepository.current().chatBackupUse, "a looser choice isn't stored")
    }

    @Test
    fun `outside a project every choice is offered, and none is shown for a chat on the phone's model`() = runTest {
        val g = graph()
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val vm = chatVm(g, chat)
        val choice = assertNotNull(vm.shown { it != null })
        assertNull(choice.project)
        assertTrue(BackupUse.entries.all(choice::allows))

        val onPhone = g.conversations.create(phone.id).id
        assertNull(ChatBackupViewModel.choiceFor(g.settingsRepository.current(), g.conversations.get(onPhone)))
        val agent = g.externalAgents.create("claude-acp", projectId = null, hostId = null)
        assertNull(ChatBackupViewModel.choiceFor(g.settingsRepository.current(), g.conversations.get(agent)))
    }

    @Test
    fun `a staged delete keeps the chats' choices through Undo, and the delete itself drops them`() = runTest {
        val g = graph()
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val vm = main.own(
            ConversationsViewModel(
                g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository,
                appLock = lock, browser = g.browser, drafts = ChatDrafts(dir = null), external = g.externalAgents,
                notices = {}, appScope = null,
            ),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        suspend fun chat(text: String) = g.conversations.create(ScriptedProvider.config.id).id.also { g.conversations.appendUserMessage(it, text) }
        val a = chat("one")
        val b = chat("two")
        g.settingsRepository.setChatBackupUse(a, BackupUse.NONE)
        g.settingsRepository.setChatBackupUse(b, BackupUse.SAME_PROVIDER)
        vm.uiState.first { it is ConversationsUiState.Ready && it.rows.size == 2 }
        runCurrent()

        // Both selected and deleted, then Undo: nothing of either was cleaned.
        assertEquals(setOf(a, b), vm.stageDelete(listOf(a, b)).toSet())
        vm.undoDelete(listOf(a, b))
        assertEquals(mapOf(a to BackupUse.NONE, b to BackupUse.SAME_PROVIDER), g.settingsRepository.current().chatBackupUse)

        // Deleted for good this time: only that chat's choice goes.
        vm.stageDelete(listOf(a))
        assertEquals(1, vm.commitDelete(listOf(a)).also { advanceUntilIdle() }.await())
        assertEquals(mapOf(b to BackupUse.SAME_PROVIDER), g.settingsRepository.current().chatBackupUse)
    }
}
