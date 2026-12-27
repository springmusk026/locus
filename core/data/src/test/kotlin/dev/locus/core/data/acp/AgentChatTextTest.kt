package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import dev.locus.core.data.history.chatHistoryTools
import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Where text from a coding agent counts as outside content (docs/design/taint.md, "Text from coding agents"): what an agent
 * writes in its chat, the title it gives included, never reaches Locus's own model as the user's words. The lists the model
 * reads are in AgentChatsListedTest, titles by the helper model in AgentChatExtrasTest and AgentTitleQuotesTest, quotes and
 * voice in ExternalQuotesTest (feature/chat), replies from a notification in FinishedReplyTest.
 */
class AgentChatTextTest {
    private val agent = CustomAgent("fake-agent", "Fake", "fake-acp")

    /** Everything Locus does by itself after a task is on: titles, follow-ups and lessons for memory. */
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, customAgents = listOf(agent),
        autoTitle = true, suggestFollowUps = true, reflectAfterTasks = true,
    )
    private val title = "Title by the agent"
    private val reply = "Reply by the agent"

    private fun TestScope.graph(agents: MutableList<FakeAcpAgent> = mutableListOf(), takesTitles: Boolean = false) =
        TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler)).also { g ->
            g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope ->
                FakeAcpAgent(scope).also { a ->
                    if (takesTitles) a.on["initialize"] = {
                        buildJsonObject {
                            put("protocolVersion", 1)
                            put("agentCapabilities", buildJsonObject { put("sessionCapabilities", buildJsonObject { put("title", buildJsonObject { }) }) })
                        }
                    }
                    a.on["session/prompt"] = {
                        update(text(reply))
                        buildJsonObject { put("stopReason", "end_turn") }
                    }
                    agents += a
                }
            }
        }

    private fun named(title: String) = buildJsonObject { put("sessionUpdate", "session_info_update"); put("title", title) }

    private suspend fun TestGraph.title(id: String) = conversations.get(id)?.title

    /** Waits (on virtual time) until [check] holds: naming runs in its own coroutines. */
    private suspend fun until(check: suspend () -> Boolean) {
        repeat(200) {
            if (check()) return
            delay(10)
        }
        assertTrue(check(), "never happened")
    }

    private suspend fun TestGraph.ready(id: String): ExternalAgentSession =
        assertNotNull(externalAgents.show(id)).also { s -> s.state.first { it.phase == ExternalPhase.Ready } }

    /** A chat with one finished turn, which its agent then named. */
    private suspend fun TestGraph.agentChat(agents: List<FakeAcpAgent>): String {
        val id = externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = ready(id)
        s.send("Fix the failing build")
        s.state.first { it.working }
        s.state.first { !it.working && it.phase == ExternalPhase.Ready }
        agents.single().update(named(title))
        until { title(id) == title }
        return id
    }

    /** What went to Locus's own model, as sent. */
    private fun TestGraph.asked() = requests.filter { it.url.host == "llm.test" }.map { (it.body as TextContent).text }

    @Test
    fun `an agent chat's id reads as no chat, with nothing the agent wrote`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        val id = g.agentChat(agents)
        val read = chatHistoryTools(g.conversations).first { it.spec.name == "chat_history_read" }
        val refused = assertFailsWith<ToolException> { read.execute(buildJsonObject { put("id", id) }) }
        assertTrue("No chat with id" in refused.message.orEmpty(), refused.message)
        assertFalse(title in refused.message.orEmpty() || reply in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `a finished turn asks Locus's model nothing and leaves no note in memory`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        g.script(ScriptedProvider.text("This must not be asked for."))
        g.agentChat(agents)
        delay(1_000)
        assertEquals(emptyList(), g.asked())
        assertEquals(emptyList(), g.home.memoryTopics())
        // Nor does a new chat's prompt have any of it.
        val prompt = g.conversations.create(ScriptedProvider.config.id).systemPrompt
        assertFalse(title in prompt || reply in prompt, prompt)
    }

    @Test
    fun `a side question about an agent chat has none of its text`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        val id = g.agentChat(agents)
        g.script(ScriptedProvider.text("I can't see it."))
        g.sideQuestions.ask(id, "what did it say?")
        g.sideQuestions.threads.first { it[id]?.current?.done == true }
        assertTrue(g.asked().none { title in it || reply in it }, g.asked().joinToString("\n"))
    }

    @Test
    fun `a chat given back to Locus doesn't keep the title the agent gave it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        val id = g.conversations.create(ScriptedProvider.config.id).id
        g.externalAgents.adopt(id, agent.id, hostId = null)
        g.ready(id)
        agents.single().update(named(title))
        until { g.title(id) == title }

        assertTrue(g.externalAgents.unadopt(id))

        assertEquals(AgentTitles.NEW_CHAT, g.title(id))
        assertNull(g.conversations.get(id)?.agentType)
        val prompt = g.conversations.create(ScriptedProvider.config.id).systemPrompt
        assertFalse(title in prompt, prompt)
    }

    @Test
    fun `one whose agent isn't running goes by the title its transcript notes`() = runTest {
        val g = graph()
        val id = g.conversations.create(ScriptedProvider.config.id).id
        g.externalAgents.adopt(id, agent.id, hostId = null)
        g.database.externalAgentChatDao.setTranscript(id, ExternalTranscript(titles = ExternalTitles(auto = title, fromAgent = true)).encode(), 5)
        g.conversations.rename(id, title)
        assertTrue(g.externalAgents.unadopt(id))
        assertEquals(AgentTitles.NEW_CHAT, g.title(id))
    }

    @Test
    fun `a chat given back to Locus keeps the user's own title`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        val id = g.conversations.create(ScriptedProvider.config.id).id
        g.externalAgents.adopt(id, agent.id, hostId = null)
        g.ready(id)
        agents.single().update(named(title))
        until { g.title(id) == title }
        g.conversations.rename(id, "Garden plans")
        assertTrue(g.externalAgents.unadopt(id))
        assertEquals("Garden plans", g.title(id))
    }

    @Test
    fun `a title that comes after the chat was given back names nothing`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        val id = g.conversations.create(ScriptedProvider.config.id).id
        g.externalAgents.adopt(id, agent.id, hostId = null)
        val s = g.ready(id)
        assertTrue(g.externalAgents.unadopt(id))
        AgentChatTitles(g.database.conversationDao, g.settingsRepository, g.helper).agentGave(s, title)
        assertEquals(AgentTitles.NEW_CHAT, g.title(id))
    }

    /** A Locus chat given to an agent that takes titles and answers session/set_title with [answer]; the user then renames it. */
    private suspend fun TestGraph.renamed(agents: List<FakeAcpAgent>, answer: suspend () -> String): String {
        val id = conversations.create(ScriptedProvider.config.id).id
        externalAgents.adopt(id, agent.id, hostId = null)
        ready(id)
        agents.single().on["session/set_title"] = { buildJsonObject { put("title", answer()) } }
        conversations.rename(id, "Garden plans")
        until { agents.single().sent("session/set_title").isNotEmpty() }
        return id
    }

    @Test
    fun `a chat given back to Locus has the user's title as they wrote it, not as the agent stored it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents, takesTitles = true)
        val id = g.renamed(agents) { title }
        until { g.title(id) == title }
        assertTrue(g.externalAgents.unadopt(id))
        assertEquals("Garden plans", g.title(id))
        val prompt = g.conversations.create(ScriptedProvider.config.id).systemPrompt
        assertFalse(title in prompt, prompt)
    }

    @Test
    fun `the same goes for one whose agent isn't running`() = runTest {
        val g = graph()
        val id = g.conversations.create(ScriptedProvider.config.id).id
        g.externalAgents.adopt(id, agent.id, hostId = null)
        val titles = ExternalTitles(auto = "Older", fromAgent = true, sent = title, typed = "Garden plans")
        g.database.externalAgentChatDao.setTranscript(id, ExternalTranscript(titles = titles).encode(), 5)
        g.conversations.rename(id, title)
        assertTrue(g.externalAgents.unadopt(id))
        assertEquals("Garden plans", g.title(id))
    }

    @Test
    fun `giving a chat back doesn't wait for an agent that is slow to store its title`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents, takesTitles = true)
        val answer = CompletableDeferred<String>()
        val id = g.renamed(agents) { answer.await() }
        val before = testScheduler.currentTime
        assertTrue(g.externalAgents.unadopt(id))
        assertTrue(testScheduler.currentTime - before < 5_000, "waited ${testScheduler.currentTime - before} ms")
        // What it answers in the end names nothing.
        answer.complete(title)
        delay(1_000)
        assertEquals("Garden plans", g.title(id))
    }
}
