package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A reply streamed in many chunks: joined before it reaches the chat's state, in the same order, nothing lost. */
class ExternalStreamingTest {
    private class Store : ExternalChatStore {
        var transcript: ExternalTranscript? = null
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
            this.transcript = transcript
        }
        override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
    }

    private fun TestScope.session(store: Store = Store(), prompt: suspend FakeAcpAgent.(JsonObject) -> kotlinx.serialization.json.JsonElement?) = ExternalAgentSession(
        chatId = "c1",
        spec = AgentCatalog.legacy.first { it.id == "gemini" },
        where = ExternalWhere.Phone("projects/app"),
        initial = ExternalTranscript(),
        sessionId = null,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { it.on["session/prompt"] = prompt } },
        store = store,
        files = null,
        parent = backgroundScope,
        persistDelayMs = 10,
    )

    private fun thought(t: String) = buildJsonObject {
        put("sessionUpdate", "agent_thought_chunk")
        put("content", buildJsonObject { put("type", "text"); put("text", t) })
    }

    private fun tool(id: String) = buildJsonObject { put("sessionUpdate", "tool_call"); put("toolCallId", id); put("title", "Read"); put("kind", "read"); put("status", "completed") }

    @Test
    fun `a reply streamed in 3,000 chunks reaches the chat's state as a few joined changes`() = runTest {
        val chunk = "0123456789"
        val store = Store()
        val s = session(store) {
            repeat(CHUNKS) { update(text(chunk)) }
            buildJsonObject { put("stopReason", "end_turn") }
        }
        // Every state the chat's observers see while the reply streams, and how much reply text each one carries.
        var changes = 0
        var chars = 0L
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            s.state.collect { st ->
                val reply = st.transcript.items.lastOrNull() as? ExternalItem.Agent ?: return@collect
                changes++
                chars += reply.text.length
            }
        }
        s.send("Write it")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.size == 2 }
        advanceUntilIdle()
        val reply = s.state.value.transcript.items.last() as ExternalItem.Agent
        assertEquals(chunk.repeat(CHUNKS), reply.text)
        assertEquals(reply, store.transcript?.items?.last())
        // One change per chunk before (3,000 changes, ~45 million characters built); now the first chunk and the joined rest.
        println("streamed $CHUNKS chunks: $changes state changes, $chars reply characters built")
        assertTrue(changes <= 5, "state changes: $changes")
        assertTrue(chars <= 4L * CHUNKS * chunk.length, "reply characters built: $chars")
    }

    @Test
    fun `a reply still being written shows within the interval, before the turn ends`() = runTest {
        val finish = CompletableDeferred<Unit>()
        val s = session {
            update(text("Hel"))
            update(text("lo"))
            update(text(", world"))
            finish.await()
            buildJsonObject { put("stopReason", "end_turn") }
        }
        s.send("Hi")
        s.state.first { it.transcript.items.size == 2 }
        runCurrent()
        advanceTimeBy(ExternalChunks.INTERVAL_MS + 1)
        runCurrent()
        assertTrue(s.state.value.working)
        assertEquals("Hello, world", (s.state.value.transcript.items.last() as ExternalItem.Agent).text)
        finish.complete(Unit)
        s.state.first { it.phase == ExternalPhase.Ready }
    }

    @Test
    fun `chunks joined around tool calls, thoughts and other messages give the transcript the plain fold gives`() = runTest {
        val updates = listOf(
            thought("Let"), thought(" me"), thought(" look"),
            text("First"), text(" part"),
            tool("t1"),
            text("After"), text(" the tool"),
            buildJsonObject { put("sessionUpdate", "agent_message_chunk"); put("messageId", "m2"); put("content", buildJsonObject { put("type", "text"); put("text", "Other") }) },
            buildJsonObject { put("sessionUpdate", "agent_message_chunk"); put("messageId", "m2"); put("content", buildJsonObject { put("type", "text"); put("text", " message") }) },
            thought("Hmm"),
            text("End"), text("."),
        )
        val s = session {
            updates.forEach { update(it) }
            buildJsonObject { put("stopReason", "end_turn") }
        }
        s.send("Go")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.size > 1 }
        advanceUntilIdle()
        val expected = updates.fold(ExternalTranscript().user("Go", 0)) { t, u -> t.apply(AcpUpdate.parse(u)) }.settle()
        assertEquals(expected.items.map { it.key to it.textOf() }, s.state.value.transcript.items.map { it.key to it.textOf() })
    }

    private fun ExternalItem.textOf(): String = when (this) {
        is ExternalItem.User -> text
        is ExternalItem.Agent -> "agent:$messageId:$text"
        is ExternalItem.Thought -> "thought:$text"
        is ExternalItem.Tool -> "tool:${call.id}"
        is ExternalItem.Notice -> "notice:$kind"
        is ExternalItem.Handoff -> "handoff:$chatId"
    }

    private companion object {
        const val CHUNKS = 3_000
    }
}
