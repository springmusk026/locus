package dev.locus.core.data.repository

import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.UsageEventEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.RememberedApproval
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Deleting a chat takes its helper chats with it, at any depth, in one transaction (#532); a temporary chat's delete is
 * one transaction too, so a failure leaves all of it for the next sweep and its cost is never counted twice; the
 * start-up sweep removes helpers an older delete left without their chat.
 */
class ChatTreeDeleteTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun TestScope.graph() = TestGraph(backgroundScope, settings)

    private suspend fun TestGraph.row(id: String, parent: String? = null, hidden: Boolean = parent != null) =
        database.conversationDao.upsert(ConversationEntity(id, id, ScriptedProvider.config.id, "", 1, 1, hidden = hidden, parentConversationId = parent))

    private suspend fun TestGraph.usage(chat: String) =
        database.usageEventDao.insert(UsageEventEntity(conversationId = chat, source = "side_question", createdAt = 1, providerId = "p", model = "m", usageJson = null, totalMs = null))

    @Test
    fun `deleting a chat deletes its helpers and theirs, with their usage, and leaves other chats alone`() = runTest {
        val g = graph()
        g.row("research")
        g.row("helper-1", parent = "research")
        g.row("helper-2", parent = "research")
        g.row("helper-1-1", parent = "helper-1")
        g.row("other")
        g.row("other-helper", parent = "other")
        listOf("helper-1", "helper-1-1", "other-helper").forEach { g.usage(it) }

        g.conversations.delete("research")

        assertEquals(setOf("other", "other-helper"), g.database.conversationDao.observeAll().first().map { it.id }.toSet())
        assertEquals(listOf("other-helper"), g.database.usageEventRows.map { it.conversationId })
    }

    @Test
    fun `a helper's write that comes after its chat was deleted is dropped, not a foreign-key failure`() = runTest {
        val g = graph()
        g.row("chat")
        g.row("helper", parent = "chat")
        g.conversations.delete("chat")
        // The helper was stopped in a call and stores that call's "cancelled" answer only now.
        val late = dev.locus.core.model.Message("m1", "helper", dev.locus.core.model.Role.TOOL, listOf(dev.locus.core.model.Part.Text("cancelled")), 2)
        g.conversations.append(late)
        assertTrue(g.database.conversationDao.observeAll().first().isEmpty())
        assertNull(g.database.messageDao.leaf("helper"))
    }

    @Test
    fun `deleting a chat forgets the approvals its helpers were allowed`() = runTest {
        val g = graph()
        g.row("chat")
        g.row("helper", parent = "chat")
        g.row("other")
        g.settingsRepository.addRememberedApproval(RememberedApproval("r1", "run_command", ApprovalScopeKind.FOLDER, "src", conversationId = "helper", createdAt = 1), now = 1)
        g.settingsRepository.addRememberedApproval(RememberedApproval("r2", "run_command", ApprovalScopeKind.FOLDER, "docs", conversationId = "other", createdAt = 1), now = 1)

        g.conversations.delete("chat")

        assertEquals(listOf("r2"), g.settingsRepository.current().rememberedApprovals.map { it.id })
    }

    @Test
    fun `a temporary chat whose delete fails keeps everything, and the retry counts its cost once`() = runTest {
        val g = graph()
        val temp = g.conversations.create(ScriptedProvider.config.id, temporary = true).id
        g.row("temp-helper", parent = temp)
        g.row("temp-helper-helper", parent = "temp-helper")
        g.usage("temp-helper-helper")
        g.database.failTemporaryDelete = IllegalStateException("disk full")

        assertFalse(g.temporaryChats.delete(temp))
        // Nothing went: no usage copied, no helper detached or deleted.
        assertNotNull(g.conversations.get(temp))
        assertNotNull(g.database.conversationDao.get("temp-helper-helper"))
        assertEquals(listOf("temp-helper-helper"), g.database.usageEventRows.map { it.conversationId })

        g.database.failTemporaryDelete = null
        assertTrue(g.temporaryChats.delete(temp))
        assertNull(g.conversations.get(temp))
        assertNull(g.database.conversationDao.get("temp-helper"))
        assertNull(g.database.conversationDao.get("temp-helper-helper"))
        // The helper's side request stays, linked to no chat, once.
        assertEquals(listOf<String?>(null), g.database.usageEventRows.map { it.conversationId })
    }

    @Test
    fun `the start-up sweep deletes helpers whose chat is gone, and keeps the rest`() = runTest {
        val g = graph()
        g.row("alive")
        g.row("kept", parent = "alive")
        g.row("orphan", parent = "deleted-before-532")
        g.row("orphan-child", parent = "orphan")

        g.temporaryChats.sweep()

        assertNull(g.database.conversationDao.get("orphan"))
        assertNull(g.database.conversationDao.get("orphan-child"))
        assertNotNull(g.database.conversationDao.get("alive"))
        assertNotNull(g.database.conversationDao.get("kept"))
    }
}
