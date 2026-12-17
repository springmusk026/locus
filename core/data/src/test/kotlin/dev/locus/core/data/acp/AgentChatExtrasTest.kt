package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.TaskOutcome
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What an agent chat gets around a turn, as Locus's own chats do (docs/design/external-agents.md, "Titles" and
 * "After a turn"): a title from the agent or the user's own words that never overrides the user's, renames sent to an
 * agent that takes them, a receipt per turn with the cost the agent reported, and the project sorted as recent.
 */
class AgentChatExtrasTest {
    private val agent = CustomAgent("fake-agent", "Fake", "fake-acp")
    private val settings = AppSettings(customAgents = listOf(agent), autoTitle = false)

    private fun TestScope.graph(
        agents: MutableList<FakeAcpAgent>,
        settings: AppSettings = this@AgentChatExtrasTest.settings,
        configure: (FakeAcpAgent) -> Unit = {},
    ): TestGraph = TestGraph(backgroundScope, settings, dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)).also { g ->
        g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { configure(it); agents += it } }
    }

    private suspend fun TestGraph.title(id: String) = conversations.get(id)?.title

    /** Waits (on virtual time) until [check] holds: the after-turn work runs in its own coroutines. */
    private suspend fun until(check: suspend () -> Boolean) {
        repeat(200) {
            if (check()) return
            delay(10)
        }
        assertTrue(check(), "never happened")
    }

    private suspend fun ExternalAgentSession.turn(text: String) {
        send(text)
        state.first { it.working }
        state.first { !it.working && it.phase == ExternalPhase.Ready }
    }

    private fun titleUpdate(title: String) = buildJsonObject { put("sessionUpdate", "session_info_update"); put("title", title) }

    private fun usageUpdate(cost: Double) = buildJsonObject {
        put("sessionUpdate", "usage_update")
        put("used", 1000)
        put("size", 200_000)
        put("cost", buildJsonObject { put("amount", cost); put("currency", "USD") })
    }

    @Test
    fun `after small talk the chat is named after the first real request`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        assertEquals("Fake", g.title(id))
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }

        s.turn("hi there")
        until { g.title(id) == "hi there" }
        s.turn("Fix the failing Gradle build\nIt broke after the update")
        until { g.title(id) == "Fix the failing Gradle build" }
        // Small talk after that names nothing.
        s.turn("thanks")
        delay(200)
        assertEquals("Fix the failing Gradle build", g.title(id))
    }

    @Test
    fun `a name the user gave before the first message stays`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        g.conversations.rename(id, "My refactor")
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }

        s.turn("Rename the user model")
        delay(200)
        assertEquals("My refactor", g.title(id))
    }

    @Test
    fun `the agent's title replaces Locus's and the user's rename wins over it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents) { a ->
            a.on["session/prompt"] = {
                update(titleUpdate("Investigate OAuth timeout"))
                update(text("Looking"))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }

        s.turn("why does login time out")
        until { g.title(id) == "Investigate OAuth timeout" }
        // A later message doesn't put the user's words back over the agent's title.
        s.turn("Also check the refresh token flow")
        delay(200)
        assertEquals("Investigate OAuth timeout", g.title(id))

        // The user renames: the agent's next title doesn't replace it.
        g.conversations.rename(id, "Login bug")
        agents.single().update(titleUpdate("Something else"))
        delay(200)
        assertEquals("Login bug", g.title(id))
    }

    @Test
    fun `a rename is sent to an agent that takes titles, and the title it stored is kept`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val asked = CompletableDeferred<JsonObject>()
        val g = graph(agents) { a ->
            a.on["initialize"] = {
                buildJsonObject {
                    put("protocolVersion", 1)
                    put("agentCapabilities", buildJsonObject { put("sessionCapabilities", buildJsonObject { put("title", buildJsonObject { }) }) })
                }
            }
            a.on["session/set_title"] = { p -> asked.complete(p); buildJsonObject { put("title", "Login bug (normalised)") } }
        }
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        // Locus's own names aren't sent: they'd stop the agent naming the session itself.
        s.turn("Fix the login")
        delay(200)
        assertTrue(agents.single().sent("session/set_title").isEmpty())

        g.conversations.rename(id, "Login bug")
        val params = asked.await()
        assertEquals("s1", params["sessionId"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        assertEquals("Login bug", (params["title"] as kotlinx.serialization.json.JsonPrimitive).content)
        until { g.title(id) == "Login bug (normalised)" }
        delay(200)
        // Sent once: the stored title isn't sent back.
        assertEquals(1, agents.single().sent("session/set_title").size)
    }

    private val titleCapable: (FakeAcpAgent) -> Unit = { a ->
        a.on["initialize"] = {
            buildJsonObject {
                put("protocolVersion", 1)
                put("agentCapabilities", buildJsonObject { put("sessionCapabilities", buildJsonObject { put("title", buildJsonObject { }) }) })
            }
        }
        a.on["session/set_title"] = { p -> buildJsonObject { put("title", (p["title"] as kotlinx.serialization.json.JsonPrimitive).content) } }
    }

    @Test
    fun `the agent's own title is never sent back to it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents) { a ->
            titleCapable(a)
            a.on["session/prompt"] = {
                update(titleUpdate("Investigate OAuth timeout"))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        s.turn("why does login time out")
        until { g.title(id) == "Investigate OAuth timeout" }
        delay(300)
        assertTrue(agents.single().sent("session/set_title").isEmpty())
    }

    @Test
    fun `a chat saved before titles were noted doesn't send its old title on open`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents, configure = titleCapable)
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        // As an older version left it: a listed session's title cut at 60 characters, no title notes.
        g.conversations.rename(id, "A listed session title cut short by the old ver")
        g.database.externalAgentChatDao.setTranscript(id, ExternalTranscript().encode(), 1)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        delay(300)
        assertTrue(agents.single().sent("session/set_title").isEmpty())
        // And the agent's title may still replace it.
        agents.single().update(titleUpdate("Session from the list"))
        until { g.title(id) == "Session from the list" }
    }

    @Test
    fun `a helper title that comes back after the agent named the session doesn't replace it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val helperSettings = settings.copy(
            autoTitle = true, providers = listOf(ScriptedProvider.config), helperProviderId = ScriptedProvider.config.id, helperModel = "test-model",
        )
        val g = graph(agents, helperSettings)
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host == "llm.test") {
                asked.complete(Unit)
                answer.await()
                respond(ScriptedProvider.text("Helper's title"), io.ktor.http.HttpStatusCode.OK, io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", io.ktor.http.HttpStatusCode.NotFound)
            }
        }
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        s.turn("Fix the failing Gradle build")
        asked.await()
        // While the helper is answering, the agent names the session.
        agents.single().update(titleUpdate("Gradle daemon crash"))
        until { g.title(id) == "Gradle daemon crash" }
        answer.complete(Unit)
        until { g.database.usageEventDao.observeSince(0).first().any { it.conversationId == id } }
        delay(300)
        assertEquals("Gradle daemon crash", g.title(id))
        assertTrue(s.state.value.transcript.titles.fromAgent)
    }

    @Test
    fun `an agent without the title capability is never sent a rename`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        g.conversations.rename(id, "Login bug")
        delay(200)
        assertTrue(agents.single().sent("session/set_title").isEmpty())
    }

    @Test
    fun `each turn gets a receipt with its outcome and the cost it added`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        var total = 0.0
        val g = graph(agents) { a ->
            a.on["session/prompt"] = {
                total += 0.25
                update(text("Done"))
                update(usageUpdate(total))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        s.turn("First")
        s.turn("Second")

        until { g.agentTurns.observe(id).first().count { it.endedAt != null } == 2 }
        val turns = g.agentTurns.observe(id).first()
        assertEquals(listOf(TaskOutcome.DONE, TaskOutcome.DONE), turns.map { it.outcome })
        assertEquals(s.state.value.transcript.items.filterIsInstance<ExternalItem.User>().map { it.key }, turns.map { it.turnKey })
        // The session's total grew by 0.25 each turn: each turn costs 0.25, not the running total.
        assertEquals(listOf(0.25, 0.25), turns.map { it.cost })
        assertEquals(listOf("USD", "USD"), turns.map { it.currency })
        assertEquals(listOf(AgentSpend(agent.id, "USD", 0.5, 2)), g.agentTurns.spend(0).first())
    }

    @Test
    fun `a stopped turn's receipt says so`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val release = CompletableDeferred<Unit>()
        val g = graph(agents) { a ->
            a.on["session/prompt"] = {
                release.await()
                buildJsonObject { put("stopReason", "cancelled") }
            }
            a.on["session/cancel"] = { release.complete(Unit); null }
        }
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        s.send("Long job")
        s.state.first { it.working }
        s.stop()
        s.state.first { !it.working }
        until { g.agentTurns.observe(id).first().singleOrNull()?.outcome == TaskOutcome.STOPPED }
        assertNull(g.agentTurns.observe(id).first().single().cost)
    }

    @Test
    fun `how the agent ended a turn is its receipt's outcome`() {
        assertEquals(TaskOutcome.DONE, ExternalAgentSession.outcomeOf(AcpStopReason.END_TURN))
        assertEquals(TaskOutcome.STOPPED, ExternalAgentSession.outcomeOf(AcpStopReason.CANCELLED))
        assertEquals(TaskOutcome.REFUSED, ExternalAgentSession.outcomeOf(AcpStopReason.REFUSAL))
        assertEquals(TaskOutcome.STEP_LIMIT, ExternalAgentSession.outcomeOf(AcpStopReason.MAX_TOKENS))
        assertEquals(TaskOutcome.STEP_LIMIT, ExternalAgentSession.outcomeOf(AcpStopReason.MAX_TURN_REQUESTS))
    }

    @Test
    fun `a helper-model title reads only the user's words, and only with a helper the user chose`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val reply = "SECRET_AGENT_REPLY with code"
        val helperSettings = settings.copy(
            autoTitle = true, providers = listOf(ScriptedProvider.config), helperProviderId = ScriptedProvider.config.id, helperModel = "test-model",
        )
        val g = graph(agents, helperSettings) { a ->
            a.on["session/prompt"] = {
                update(text(reply))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        g.script(ScriptedProvider.text("Gradle build repair"))
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        s.turn("Fix the failing Gradle build")
        until { g.title(id) == "Gradle build repair" }
        val sent = g.requests.filter { it.url.host == "llm.test" }.map { (it.body as OutgoingContent.ByteArrayContent).bytes().decodeToString() }
        assertEquals(1, sent.size)
        assertTrue("Fix the failing Gradle build" in sent.single())
        assertFalse(reply in sent.single(), "the agent's reply never goes to the helper model")
    }

    @Test
    fun `without a chosen helper model no title request is made`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents, settings.copy(autoTitle = true, providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id))
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        s.turn("Fix the failing Gradle build")
        delay(300)
        assertTrue(g.requests.none { it.url.host == "llm.test" })
        assertEquals("Fix the failing Gradle build", g.title(id))
    }

    @Test
    fun `the project sorts as recent when a chat starts in it and when it's written in`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents)
        val project = assertNotNull(g.projects.create("App"))
        val stale = { g.database.projectDao }
        stale().upsert(stale().get(project.id)!!.copy(updatedAt = 1))
        val id = g.externalAgents.create(agent.id, projectId = project.id, hostId = null)
        assertTrue(stale().get(project.id)!!.updatedAt > 1)

        stale().upsert(stale().get(project.id)!!.copy(updatedAt = 1))
        val s = assertNotNull(g.externalAgents.show(id))
        s.state.first { it.phase == ExternalPhase.Ready }
        s.send("Hello")
        until { stale().get(project.id)!!.updatedAt > 1 }
    }

    @Test
    fun `the agent's session list names the chats that go on with its sessions`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents) { a ->
            a.on["initialize"] = {
                buildJsonObject {
                    put("protocolVersion", 1)
                    put("agentCapabilities", buildJsonObject { put("loadSession", true); put("sessionCapabilities", buildJsonObject { put("list", buildJsonObject { }) }) })
                }
            }
            a.on["session/list"] = {
                buildJsonObject {
                    put(
                        "sessions",
                        kotlinx.serialization.json.buildJsonArray {
                            add(buildJsonObject { put("sessionId", "old-1"); put("cwd", "/workspace"); put("title", "Upgrade Kotlin") })
                            add(buildJsonObject { put("sessionId", "old-2"); put("cwd", "/workspace"); put("title", "Renamed by agent") })
                        },
                    )
                }
            }
        }
        val listed = g.externalAgents.create(agent.id, projectId = null, hostId = null, sessionId = "old-1", title = "Kotlin")
        val renamed = g.externalAgents.create(agent.id, projectId = null, hostId = null, sessionId = "old-2", title = "Old name")
        g.conversations.rename(renamed, "Mine")

        g.externalAgents.previousSessions(agent.id, projectId = null)
        assertEquals("Upgrade Kotlin", g.title(listed))
        assertEquals("Mine", g.title(renamed))
        assertTrue(ExternalTranscript.decode(g.database.externalAgentChatDao.get(listed)!!.transcript).titles.fromAgent)
    }
}
