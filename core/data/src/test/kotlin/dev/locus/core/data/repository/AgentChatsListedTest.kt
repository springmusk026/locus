package dev.locus.core.data.repository

import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.ExternalActivity
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.history.chatHistoryTools
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * External-agent chats in the user's lists (docs/design/unified-agent-chats.md): [ConversationRepository.listed],
 * [ConversationRepository.listedEmptyIds] and [ConversationRepository.searchListed] show them, while everything the
 * model reads ([ConversationRepository.all], allOnce, search, a new chat's recent chats, chat_history) never does, and
 * the runner refuses to run Locus's loop in one.
 */
class AgentChatsListedTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )
    private val provider = ScriptedProvider.config.id

    private fun TestScope.graph() = TestGraph(backgroundScope, settings)

    /** A Codex chat titled [title]; with [said], the user wrote that and the agent answered [reply]. */
    private suspend fun TestGraph.agentChat(title: String, said: String? = null, reply: String = "On it."): String {
        val id = externalAgents.create("codex-acp", projectId = null, hostId = null)
        conversations.rename(id, title)
        if (said != null) say(id, said, reply)
        return id
    }

    private suspend fun TestGraph.say(id: String, text: String, reply: String = "On it.") {
        val transcript = ExternalTranscript(listOf(ExternalItem.User("u0", text, 1), ExternalItem.Agent("a1", reply)), next = 2)
        database.externalAgentChatDao.setTranscript(id, transcript.encode(), 5)
    }

    private suspend fun TestGraph.ownChat(text: String, title: String): String {
        val id = conversations.create(provider).id
        conversations.appendUserMessage(id, text)
        conversations.rename(id, title)
        return id
    }

    @Test
    fun `a transcript's items carry the type the empty-chat query reads`() {
        // EXTERNAL_EMPTY_IDS looks for json_extract(value, '$.type') = 'user' in '$.items'.
        val item = Json.parseToJsonElement(ExternalTranscript().user("hi", 1).encode()).jsonObject["items"]!!.jsonArray.single().jsonObject
        assertEquals("user", item["type"]!!.jsonPrimitive.content)
        // A new chat's transcript has no items at all (defaults aren't written): empty too.
        assertFalse("items" in ExternalTranscript().encode())
    }

    @Test
    fun `agent chats are listed with their agent, and count as empty until the user writes`() = runTest {
        val g = graph()
        val own = g.ownChat("Plan a trip to Lisbon", "Lisbon trip")
        val agent = g.agentChat("Fix the build")
        assertEquals(setOf(own, agent), g.conversations.listed.first().map { it.id }.toSet())
        assertEquals(mapOf(agent to "codex-acp"), g.conversations.agentOfChat.first())
        assertTrue(agent in g.conversations.listedEmptyIds.first())

        g.say(agent, "Fix the flaky gradle cache")
        assertFalse(agent in g.conversations.listedEmptyIds.first())
        // An empty Locus chat is still in the set.
        val blank = g.conversations.create(provider).id
        assertTrue(blank in g.conversations.listedEmptyIds.first())
    }

    @Test
    fun `nothing the model reads ever has an agent chat`() = runTest {
        val g = graph()
        val own = g.ownChat("Plan a trip to Lisbon", "Lisbon trip")
        val agent = g.agentChat("Gradle cache fix", said = "Fix the flaky gradle cache")

        // all and allOnce: recovery after a restart, memory suggestions and chat_history's listing read these.
        assertEquals(listOf(own), g.conversations.allOnce().map { it.id })
        assertEquals(listOf(own), g.conversations.all.first().map { it.id })
        // The model's search (chat_history_search), by title and by text.
        assertTrue(g.conversations.search("gradle").isEmpty())
        assertTrue(g.conversations.search("flaky").isEmpty())
        // A new chat's frozen recent chats.
        val next = g.conversations.create(provider)
        assertTrue("Lisbon trip" in next.systemPrompt, next.systemPrompt)
        assertFalse("Gradle cache fix" in next.systemPrompt)
        assertFalse(agent in next.systemPrompt)
        // chat_history_search, listing and searching.
        val tool = chatHistoryTools(g.conversations).first { it.spec.name == "chat_history_search" }
        val listing = tool.execute(buildJsonObject {}).content
        assertTrue("Lisbon trip" in listing, listing)
        assertFalse("Gradle" in listing, listing)
        assertFalse("Gradle" in tool.execute(buildJsonObject { put("query", "gradle") }).content)

        // The user's own search finds it.
        assertEquals(listOf(agent), g.conversations.searchListed("gradle").map { it.conversation.id })
    }

    @Test
    fun `the user's search finds an agent chat with or without accents, in any case`() = runTest {
        val g = graph()
        val french = g.agentChat("One", said = "Book a café near Über's office")
        val russian = g.agentChat("Two", said = "Привет, проверь сборку")
        val plain = g.agentChat("Three", said = "Book a cafe")
        suspend fun found(query: String) = g.conversations.searchListed(query).map { it.conversation.id }.toSet()

        assertEquals(setOf(french, plain), found("cafe"))
        assertEquals(setOf(french, plain), found("Café"))
        assertEquals(setOf(french), found("über"))
        assertEquals(setOf(french), found("UBER"))
        assertEquals(setOf(russian), found("привет"))
        assertEquals(emptySet(), found("tea"))
    }

    @Test
    fun `the search gives Locus's own hits before it reads agent chats, and stops at the limit`() = runTest {
        val g = graph()
        val own = g.ownChat("Book a cafe", "Trip")
        val agents = (1..4).map { g.agentChat("Chat $it", said = "Book a café") }
        val ready = mutableListOf<List<String>>()
        val all = g.conversations.searchListed("cafe") { hits -> ready += hits.map { it.conversation.id } }
        assertEquals(listOf(listOf(own)), ready)
        assertEquals((agents + own).toSet(), all.map { it.conversation.id }.toSet())
        assertEquals(2, g.conversations.searchListed("cafe", limit = 2).size)

        // With none of its own there's nothing to show yet.
        g.agentChat("Other", said = "only the agent knows zebra")
        ready.clear()
        assertEquals(1, g.conversations.searchListed("zebra") { hits -> ready += hits.map { it.conversation.id } }.size)
        assertTrue(ready.isEmpty())
    }

    @Test
    fun `the user's search finds an agent chat by its words, not by the JSON around them`() = runTest {
        val g = graph()
        val own = g.ownChat("Plan a trip to Lisbon", "Lisbon trip")
        val agent = g.agentChat("Build fix", said = "the gradle daemon died", reply = "Restarted it")
        g.agentChat("Untouched agent chat")

        assertEquals(listOf(agent), g.conversations.searchListed("daemon").map { it.conversation.id })
        assertEquals(listOf(agent), g.conversations.searchListed("restart").map { it.conversation.id })
        assertEquals(listOf(agent), g.conversations.searchListed("build").map { it.conversation.id })
        // Every word must match, as in Locus's chats.
        assertTrue(g.conversations.searchListed("daemon lisbon").isEmpty())
        // The transcript's JSON keys aren't text.
        assertTrue(g.conversations.searchListed("type").isEmpty())
        assertTrue(g.conversations.searchListed("key").isEmpty())
        // Hits from transcripts carry a snippet of the matching message, as Locus's own chats do.
        val hit = assertNotNull(g.conversations.searchListed("daemon").single().message)
        assertEquals("the gradle daemon died", hit.snippet.text)
        assertEquals("u0", hit.id)
        assertNotNull(g.conversations.searchListed("lisbon").single { it.conversation.id == own }.message)
        // Titles of agent chats match on single letters as titles do.
        assertTrue(g.conversations.searchListed("u").any { it.conversation.title == "Untouched agent chat" })
    }

    @Test
    fun `the runner stores and sends nothing in an agent chat`() = runTest {
        val g = graph()
        g.script(ScriptedProvider.text("This must not be asked for."))
        val agent = g.agentChat("Fix the build")
        val created = g.database.externalAgentChatDao.get(agent)!!.transcript

        g.runner.send(agent, "hello")
        // A send to it starts nothing that lasts; wait until no run holds a slot.
        g.runner.states.first { it[agent]?.running != true }
        while (g.runner.activeCount > 0) delay(5)
        val run = assertNotNull(g.runner.sendFromApp(agent, "from another app", "note"))
        g.runner.awaitRun(run)

        assertTrue(g.conversations.history(agent).isEmpty())
        assertTrue(g.requests.none { it.url.host == "llm.test" })
        // Still an agent chat with its own transcript, untouched.
        assertTrue(g.conversations.get(agent)!!.external)
        assertEquals(created, g.database.externalAgentChatDao.get(agent)!!.transcript)
    }

    @Test
    fun `an agent's activity is working, asking, or nothing for the lists`() {
        assertNull(ExternalActivity.of(ExternalChatState(phase = ExternalPhase.Ready)))
        assertEquals(ExternalActivity(working = true, asking = false), ExternalActivity.of(ExternalChatState(phase = ExternalPhase.Working(1))))
        val question = ExternalPermission(1, AcpToolCall("t", "Edit build.gradle"), listOf(AcpPermissionOption("ok", "Allow", null)))
        assertEquals(
            ExternalActivity(working = true, asking = true),
            ExternalActivity.of(ExternalChatState(phase = ExternalPhase.Working(1), permissions = listOf(question))),
        )
        val signIn = ExternalPhase.SignIn(emptyList(), terminal = null)
        // A sign-in with a message waiting for it needs the user; one nobody waits on doesn't.
        assertEquals(ExternalActivity(working = false, asking = true), ExternalActivity.of(ExternalChatState(phase = signIn, queued = "hi")))
        assertNull(ExternalActivity.of(ExternalChatState(phase = signIn)))
    }
}
