package dev.locus.core.data.repository

import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.repository.ConversationRepository.Adoption
import dev.locus.core.database.ExternalAgentChatEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Conversation
import dev.locus.core.model.ImportedChats
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Turning an empty Locus chat into a coding agent's in place and back (docs/design/unified-agent-chats.md, "Picking an
 * agent"): [ConversationRepository.adoptForAgent] and [ConversationRepository.unadoptAgent] under the write lock, with
 * their guards, and a send racing the conversion.
 */
class AgentAdoptionTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )
    private val provider = ScriptedProvider.config.id

    private fun TestScope.graph() = TestGraph(backgroundScope, settings)

    private fun row(id: String, now: Long = 1L) = ExternalAgentChatEntity(id, "codex-acp", null, "", null, ExternalTranscript().encode(), now, now)

    @Test
    fun `an empty chat becomes the agent's, hidden from the model, and keeps its prompt`() = runTest {
        val g = graph()
        val chat = g.conversations.create(provider)

        assertEquals(Adoption.ADOPTED, g.externalAgents.adopt(chat.id, "codex-acp", hostId = null))

        val now = assertNotNull(g.conversations.get(chat.id))
        assertEquals(Conversation.EXTERNAL_AGENT, now.agentType)
        assertTrue(now.hidden)
        assertEquals(chat.systemPrompt, now.systemPrompt)
        assertEquals("codex-acp", g.database.externalAgentChatDao.get(chat.id)?.agentId)
        // Out of everything the model reads.
        assertTrue(g.conversations.allOnce().none { it.id == chat.id })
    }

    @Test
    fun `a chat with a message stays Locus's`() = runTest {
        val g = graph()
        val chat = g.conversations.create(provider)
        g.conversations.appendUserMessage(chat.id, "hello")

        assertEquals(Adoption.HAS_MESSAGES, g.externalAgents.adopt(chat.id, "codex-acp", hostId = null))
        assertNull(g.conversations.get(chat.id)?.agentType)
        assertNull(g.database.externalAgentChatDao.get(chat.id))
    }

    @Test
    fun `temporary, helper, imported, agent-made and unknown chats are refused`() = runTest {
        val g = graph()
        val temporary = g.conversations.create(provider, temporary = true)
        val parent = g.conversations.create(provider)
        val helper = g.conversations.createHelper("helper-1", parent.id, "call-1", "general", "Helper", provider, null, "prompt")
        val imported = ImportedChats.chatId(ChatImportSource.entries.first(), "abc")
        g.database.conversationDao.upsert(assertNotNull(g.database.conversationDao.get(parent.id)).copy(id = imported))
        val agentChat = g.externalAgents.create("codex-acp", projectId = null, hostId = null)

        for (id in listOf(temporary.id, helper.id, imported, agentChat, "missing")) {
            assertEquals(Adoption.REFUSED, g.externalAgents.adopt(id, "codex-acp", hostId = null), id)
        }
        assertNull(g.conversations.get(temporary.id)?.agentType)
        assertEquals("general", g.conversations.get(helper.id)?.agentType)
        assertNull(g.database.externalAgentChatDao.get(temporary.id))
    }

    @Test
    fun `an unknown agent or a machine the project isn't linked to is refused`() = runTest {
        val g = graph()
        val chat = g.conversations.create(provider)

        assertEquals(Adoption.REFUSED, g.externalAgents.adopt(chat.id, "no-such-agent", hostId = null))
        assertEquals(Adoption.REFUSED, g.externalAgents.adopt(chat.id, "codex-acp", hostId = "some-host"))
        assertNull(g.conversations.get(chat.id)?.agentType)
    }

    @Test
    fun `a send after the conversion stores nothing in Locus's thread`() = runTest {
        val g = graph()
        val chat = g.conversations.create(provider)
        assertEquals(Adoption.ADOPTED, g.conversations.adoptForAgent(chat.id) { row(it.id) })

        g.conversations.appendUserMessage(chat.id, "too late")

        assertNull(g.database.messageDao.leaf(chat.id))
        assertTrue(g.conversations.observeMessages(chat.id).first().isEmpty())
    }

    @Test
    fun `a send racing the conversion waits for it, then stores nothing`() = runTest {
        val g = graph()
        val chat = g.conversations.create(provider)
        val gate = CompletableDeferred<Unit>()
        // The conversion holds the write lock while its row is made.
        val adopting = async { g.conversations.adoptForAgent(chat.id) { gate.await(); row(it.id) } }
        runCurrent()
        val sending = async { g.conversations.appendUserMessage(chat.id, "racing") }
        runCurrent()
        assertFalse(sending.isCompleted)

        gate.complete(Unit)
        assertEquals(Adoption.ADOPTED, adopting.await())
        sending.await()

        assertNull(g.database.messageDao.leaf(chat.id))
        assertEquals(Conversation.EXTERNAL_AGENT, g.conversations.get(chat.id)?.agentType)
    }

    @Test
    fun `a send that lands first refuses the conversion`() = runTest {
        val g = graph()
        val chat = g.conversations.create(provider)
        val sending = async { g.conversations.appendUserMessage(chat.id, "first") }
        sending.await()

        assertEquals(Adoption.HAS_MESSAGES, g.conversations.adoptForAgent(chat.id) { row(it.id) })
        assertNotNull(g.database.messageDao.leaf(chat.id))
        assertNull(g.conversations.get(chat.id)?.agentType)
    }

    @Test
    fun `an adopted chat goes back to Locus until the user writes to the agent`() = runTest {
        val g = graph()
        val chat = g.conversations.create(provider)
        g.externalAgents.adopt(chat.id, "codex-acp", hostId = null)

        assertTrue(g.externalAgents.unadopt(chat.id))

        val back = assertNotNull(g.conversations.get(chat.id))
        assertNull(back.agentType)
        assertFalse(back.hidden)
        assertNull(g.database.externalAgentChatDao.get(chat.id))
        // And Locus can write in it again.
        g.conversations.appendUserMessage(chat.id, "hello Locus")
        assertNotNull(g.database.messageDao.leaf(chat.id))
    }

    @Test
    fun `a written-in adopted chat, or one made as an agent chat, stays the agent's`() = runTest {
        val g = graph()
        val chat = g.conversations.create(provider)
        g.externalAgents.adopt(chat.id, "codex-acp", hostId = null)
        g.database.externalAgentChatDao.setTranscript(chat.id, ExternalTranscript().user("hi", 1).encode(), 5)
        val made = g.externalAgents.create("codex-acp", projectId = null, hostId = null)
        val own = g.conversations.create(provider)

        assertFalse(g.externalAgents.unadopt(chat.id))
        assertFalse(g.externalAgents.unadopt(made))
        assertFalse(g.conversations.unadoptAgent(own.id))
        assertEquals(Conversation.EXTERNAL_AGENT, g.conversations.get(chat.id)?.agentType)
        assertEquals(Conversation.EXTERNAL_AGENT, g.conversations.get(made)?.agentType)
    }

    @Test
    fun `an unreadable transcript counts as written`() {
        assertTrue(ExternalTranscript.unwritten(ExternalTranscript().encode()))
        assertFalse(ExternalTranscript.unwritten(ExternalTranscript().user("hi", 1).encode()))
        assertFalse(ExternalTranscript.unwritten("{not json"))
    }
}
