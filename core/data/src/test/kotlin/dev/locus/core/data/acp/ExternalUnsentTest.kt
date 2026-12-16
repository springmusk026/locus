package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A message typed before the agent was ready that never reached it (the start failed, or Stop while starting)
 * is kept as not sent, with Send again and Discard, as the normal chat keeps its unsent messages.
 */
class ExternalUnsentTest {
    private val spec = AgentCatalog.legacy.first { it.id == "gemini" }

    private fun TestScope.session(agents: MutableList<FakeAcpAgent>, configure: (Int, FakeAcpAgent) -> Unit = { _, _ -> }): ExternalAgentSession = ExternalAgentSession(
        chatId = "c1",
        spec = spec,
        where = ExternalWhere.Phone("projects/app"),
        initial = ExternalTranscript(),
        sessionId = null,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { configure(agents.size, it); agents += it } },
        store = object : ExternalChatStore {
            override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) = Unit
            override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
        },
        files = null,
        parent = backgroundScope,
        persistDelayMs = 10,
        signedIn = { true },
    )

    private fun FakeAcpAgent.hangOnNewSession() {
        on["session/new"] = { _ ->
            CompletableDeferred<Unit>().await()
            null
        }
    }

    private fun FakeAcpAgent.promptText(): String =
        ((sent("session/prompt").single().params()["prompt"] as JsonArray)[0] as JsonObject)["text"].let { (it as JsonPrimitive).content }

    @Test
    fun `a message whose agent failed to start is kept as not sent, and Send again sends it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        // The first start never opens a session; the second works.
        val s = session(agents) { n, a -> if (n == 0) a.hangOnNewSession() }
        s.send("Fix the build")
        val failed = s.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        val unsent = assertNotNull(failed.unsent, "the message is kept")
        assertEquals("Fix the build", unsent.text)
        assertEquals(failed.transcript.items.filterIsInstance<ExternalItem.User>().single().key, unsent.key)
        s.resend()
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertEquals("Fix the build", agents.last().promptText())
        assertNull(s.state.value.unsent)
        // Still one bubble: sending again doesn't add the message twice.
        assertEquals(1, s.state.value.transcript.items.count { it is ExternalItem.User })
    }

    @Test
    fun `Stop while the agent starts keeps the message as not sent`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val hold = CompletableDeferred<Unit>()
        val s = session(agents) { _, a -> a.on["initialize"] = { hold.await(); null } }
        s.send("Hello")
        s.state.first { it.connecting }
        s.stop()
        val stopped = s.state.first { it.phase is ExternalPhase.Offline && it.unsent != null }
        assertNull(stopped.queued)
        assertEquals("Hello", stopped.unsent?.text)
    }

    @Test
    fun `Discard drops the message that wasn't sent, bubble and all, and gives its text back`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents) { _, a -> a.hangOnNewSession() }
        s.send("Never mind")
        s.state.first { it.unsent != null }
        assertEquals("Never mind", s.discardUnsent())
        assertNull(s.state.value.unsent)
        assertTrue(s.state.value.transcript.items.none { it is ExternalItem.User })
    }

    @Test
    fun `a new message after one that wasn't sent sends both, in order`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents) { n, a -> if (n == 0) a.hangOnNewSession() }
        s.send("First")
        s.state.first { it.unsent != null }
        s.send("Second")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertEquals("First\n\nSecond", agents.last().promptText())
        assertNull(s.state.value.unsent)
    }
}
