package dev.locus.core.data.acp

import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A closed agent chat lets go of its session a while later, and opens again from what's stored (docs/design/external-agents.md, "Reopening a chat"). */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentChatReleaseTest {
    private val agent = CustomAgent("fake-agent", "Fake", "fake-acp")

    private fun TestScope.graph(configure: (FakeAcpAgent) -> Unit = {}) = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent))).also { g ->
        g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also(configure) }
    }

    /** A chat with an answered message, on screen. */
    private suspend fun TestGraph.answered(): ExternalAgentSession {
        val session = assertNotNull(externalAgents.show(externalAgents.create(agent.id, projectId = null, hostId = null)))
        session.send("Hi")
        session.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.lastOrNull() is ExternalItem.Agent }
        return session
    }

    private fun TestScope.wait(time: kotlin.time.Duration) {
        advanceTimeBy(time)
        runCurrent()
    }

    @Test
    fun `a closed chat's session goes, and the chat opens again as it was`() = runTest {
        val g = graph()
        val session = g.answered()
        g.externalAgents.left(session.chatId)
        session.state.first { it.phase == ExternalPhase.Offline() }
        // Saved as it closed.
        wait(5.seconds)
        assertTrue(session.chatId in g.externalAgents.turns.first())
        val updated = g.externalAgents.chats.first().single().updatedAt

        wait(ExternalAgents.RELEASE_AFTER + 5.seconds)
        assertTrue(g.externalAgents.turns.first().isEmpty())
        assertEquals(updated, g.externalAgents.chats.first().single().updatedAt)

        val again = assertNotNull(g.externalAgents.show(session.chatId))
        assertNotSame(session, again)
        assertEquals(session.state.value.transcript.items, again.state.value.transcript.items)
        again.state.first { it.phase == ExternalPhase.Ready }
    }

    @Test
    fun `a chat opened again soon keeps its session, also when the new screen comes before the old one goes`() = runTest {
        val g = graph()
        val session = g.answered()
        g.externalAgents.left(session.chatId)
        wait(30.seconds)
        assertSame(session, g.externalAgents.show(session.chatId))
        wait(ExternalAgents.RELEASE_AFTER * 2)
        assertSame(session, g.externalAgents.open(session.chatId))

        // A second screen, then the first one closes.
        g.externalAgents.show(session.chatId)
        g.externalAgents.left(session.chatId)
        wait(ExternalAgents.RELEASE_AFTER * 2)
        assertSame(session, g.externalAgents.open(session.chatId))
    }

    @Test
    fun `a session that holds something unsent or failed stays`() = runTest {
        val g = graph { a -> a.on["session/prompt"] = { error(received.last()["id"]!!, -32603, "Overloaded"); null } }
        val session = assertNotNull(g.externalAgents.show(g.externalAgents.create(agent.id, projectId = null, hostId = null)))
        session.send("Hi")
        session.state.first { it.failed != null }
        g.externalAgents.left(session.chatId)
        wait(ExternalAgents.RELEASE_AFTER * 2)
        assertSame(session, g.externalAgents.open(session.chatId))
        assertNotNull(session.state.value.failed)
    }

    @Test
    fun `the list of earlier sessions follows the start, not how the last one ended`() = runTest {
        var starts = 0
        val g = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent)))
        g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope ->
            if (starts++ == 0) error("no")
            FakeAcpAgent(scope).also { a ->
                a.on["initialize"] = { Json.parseToJsonElement("""{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"list":{}}}}""") }
                a.on["session/list"] = { Json.parseToJsonElement("""{"sessions":[{"sessionId":"a","cwd":"/workspace"}]}""") }
            }
        }
        val session = assertNotNull(g.externalAgents.show(g.externalAgents.create(agent.id, projectId = null, hostId = null)))
        session.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        assertEquals(listOf("a"), session.listSessions().sessions.map { it.sessionId })
    }

    @Test
    fun `a list asked for while the start is stopped or a move runs ends`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent)))
        g.externalAgents.launcher = ExternalLauncher { _, _, _ -> awaitCancellation() }
        val session = assertNotNull(g.externalAgents.open(g.externalAgents.create(agent.id, projectId = null, hostId = null)))
        val list = async { runCatching { session.listSessions() }.exceptionOrNull() }
        session.state.first { it.connecting }
        session.stop()
        assertTrue(list.await() is AcpException)

        session.move.stop()
        assertTrue(runCatching { session.listSessions() }.exceptionOrNull() is AcpException)
        assertEquals(0, testScheduler.currentTime / START_LIMIT_MS)
    }

    @Test
    fun `a session with files to name that couldn't go stays until the chat has said so`() = runTest {
        val g = graph()
        val session = g.answered()
        val refused = AttachResult.Failed("notes.pdf", AttachRefusal.NO_ROUTE)
        session.sends.leftOut.value = listOf(refused)
        g.externalAgents.left(session.chatId)
        wait(ExternalAgents.RELEASE_AFTER * 2)
        assertSame(session, g.externalAgents.open(session.chatId))
        assertEquals(listOf(refused), session.sends.leftOut.value)
    }

    private companion object {
        const val START_LIMIT_MS = 180_000L
    }
}
