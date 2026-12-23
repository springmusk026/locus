package dev.locus.core.data.repository

import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupUse
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A project's and a chat's backup choice (#850) go with them wherever the other per-project settings and the chat's
 * "Allow for this chat" approvals go: one chat, a task's run chats, temporary chats, a project. A branch keeps its
 * source's choice.
 */
class BackupUseCleanupTest {
    private val settings = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false)

    private suspend fun TestGraph.choices() = settingsRepository.current().let { it.projectBackupUse to it.chatBackupUse }

    @Test
    fun `deleting a chat drops its choice and leaves the others`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val gone = g.conversations.create(ScriptedProvider.config.id).id
        val kept = g.conversations.create(ScriptedProvider.config.id).id
        g.settingsRepository.setChatBackupUse(gone, BackupUse.NONE)
        g.settingsRepository.setChatBackupUse(kept, BackupUse.SAME_PROVIDER)

        ChatDeleter(g.conversations, g.runner, browser = null, drafts = null, external = null, appLock = null).delete(gone, external = false)

        assertEquals(mapOf(kept to BackupUse.SAME_PROVIDER), g.choices().second)
    }

    @Test
    fun `a task's run chats deleted by retention take their choices with them`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val run = g.conversations.create(ScriptedProvider.config.id).id
        g.database.conversationDao.upsert(g.database.conversationDao.get(run)!!.copy(runOfTaskId = "t"))
        g.settingsRepository.setChatBackupUse(run, BackupUse.NONE)

        val gone = ChatDeleter(g.conversations, g.runner, browser = null, drafts = null, external = null, appLock = null).deleteRunChats("t", listOf(run))

        assertEquals(listOf(run), gone)
        assertEquals(emptyMap(), g.choices().second)
    }

    @Test
    fun `a temporary chat works with a choice, and the sweep that deletes it drops it`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val temp = g.conversations.create(ScriptedProvider.config.id, temporary = true).id
        g.settingsRepository.setChatBackupUse(temp, BackupUse.SAME_PROVIDER)
        assertEquals(BackupUse.SAME_PROVIDER, dev.locus.core.model.BackupRules.effective(g.settingsRepository.current(), null, temp))

        assertEquals(1, g.temporaryChats.sweep())

        assertEquals(emptyMap(), g.choices().second)
    }

    @Test
    fun `deleting a project drops its choice, and its chats keep their own`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val garden = assertNotNull(g.projects.create("Garden"))
        val taxes = assertNotNull(g.projects.create("Taxes"))
        val chat = g.conversations.create(ScriptedProvider.config.id, projectId = garden.id).id
        g.settingsRepository.setProjectBackupUse(garden.id, BackupUse.NONE)
        g.settingsRepository.setProjectBackupUse(taxes.id, BackupUse.SAME_PROVIDER)
        g.settingsRepository.setChatBackupUse(chat, BackupUse.SAME_PROVIDER)

        g.projects.delete(garden.id)

        assertEquals(mapOf(taxes.id to BackupUse.SAME_PROVIDER) to mapOf(chat to BackupUse.SAME_PROVIDER), g.choices())
    }

    @Test
    fun `a branch keeps its source's choice, a chat moved into a project follows the project`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val source = g.conversations.create(ScriptedProvider.config.id).id
        val first = Message("m1", source, Role.USER, listOf(Part.Text("hello")), 1)
        g.conversations.append(first)
        g.settingsRepository.setChatBackupUse(source, BackupUse.SAME_PROVIDER)

        val branch = assertNotNull(g.conversations.fork(source, first.id, inclusive = true))

        assertEquals(BackupUse.SAME_PROVIDER, g.choices().second[branch.id])
        // A chat with no choice of its own is copied with none.
        val plain = g.conversations.create(ScriptedProvider.config.id).id
        g.conversations.append(Message("m2", plain, Role.USER, listOf(Part.Text("hi")), 2))
        val plainBranch = assertNotNull(g.conversations.fork(plain, "m2", inclusive = true))
        assertNull(g.choices().second[plainBranch.id])

        // Moved before its first message: its project's choice applies from then on.
        val project = assertNotNull(g.projects.create("Strict"))
        g.settingsRepository.setProjectBackupUse(project.id, BackupUse.NONE)
        val empty = g.conversations.create(ScriptedProvider.config.id).id
        g.conversations.moveToProject(empty, project.id)
        val moved = assertNotNull(g.conversations.get(empty))
        assertEquals(BackupUse.NONE, dev.locus.core.model.BackupRules.effective(g.settingsRepository.current(), moved.projectId, moved.id))
    }
}
