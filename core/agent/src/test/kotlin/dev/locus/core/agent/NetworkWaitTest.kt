package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A request whose connection fails while the phone has no network waits for one (docs/design/stream-timeouts.md). */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkWaitTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)
    private val network = MutableStateFlow(true)

    /** Fails to connect while [network] is down (or [blocked]), else plays [replies]; the last one repeats. */
    private inner class Phone(private val replies: List<AssistantTurn>, override val online: StateFlow<Boolean>? = network) : ChatModel {
        var requests = 0
        var answered = 0
        var blocked: () -> Boolean = { !network.value }

        /** Runs in the middle of the first reply, after its first words. */
        var midReply: (() -> Unit)? = null
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests++
            if (blocked()) throw IOException("Unable to resolve host")
            emit(ChatEvent.TextDelta("Let me"))
            midReply?.let { drop ->
                midReply = null
                drop()
                throw IOException("Software caused connection abort")
            }
            emit(ChatEvent.Completed(replies[minOf(answered++, replies.lastIndex)]))
        }
    }

    private class Touch : Tool {
        var runs = 0
        override val risk = ToolRisk.WRITE
        override val spec = ToolSpec("touch", "test", ObjectSchema().build())
        override fun describe(args: JsonObject) = "touch"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("ok").also { runs++ }
    }

    private object Store : TranscriptStore {
        override suspend fun append(message: Message) = Unit
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private val calls = AssistantTurn("", listOf(Part.ToolCall("a", "touch", "{}")), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null, usage = TokenUsage(900, 20))
    private val done = AssistantTurn("Done.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null, usage = TokenUsage(10, 5))

    private var ids = 0
    private val tool = Touch()
    private val events = mutableListOf<AgentEvent>()

    private fun TestScope.start(model: ChatModel, compaction: CompactionSetup? = null) = launch {
        AgentLoop(model, ToolRegistry(listOf(tool)), { ToolPolicy.ALLOW }, { true }, Store, AgentConfig(compaction = compaction), { "id${ids++}" })
            .run(conversation, listOf(user)).collect { events += it }
    }

    private val waits get() = events.filterIsInstance<AgentEvent.WaitingForNetwork>().map { it.waiting }
    private val outcome get() = (events.last() as AgentEvent.Finished).outcome

    @Test
    fun `a reply cut off by losing the network goes on minutes later, and its tool runs once`() = runTest {
        val model = Phone(listOf(calls, done)).apply { midReply = { network.value = false } }
        start(model)
        advanceTimeBy(5 * 60_000L)
        assertEquals(listOf(true), waits, "it waits, long after three retries would have ended it")
        assertEquals(0, tool.runs)

        network.value = true
        runCurrent()

        assertEquals(Outcome.Completed, outcome)
        assertEquals(listOf(true, false), waits)
        assertEquals(1, tool.runs)
        assertEquals(2, model.answered)
        // Only the attempt that had started answering was billed besides the replies; the tries without a network weren't.
        assertEquals(1, events.count { it is AgentEvent.AttemptBilled })
        assertTrue(events.none { it is AgentEvent.Retrying }, "waiting isn't counted as a retry")
    }

    @Test
    fun `it goes out at once when the network is back`() = runTest {
        network.value = false
        start(Phone(listOf(done)))
        advanceTimeBy(40_000)
        network.value = true
        runCurrent()
        assertEquals(Outcome.Completed, outcome)
        assertEquals(40_000, currentTime)
    }

    @Test
    fun `Stop ends the wait at once and nothing goes out after it`() = runTest {
        network.value = false
        val model = Phone(listOf(done))
        val run = start(model)
        advanceTimeBy(10_000)
        run.cancelAndJoin()
        assertEquals(10_000, currentTime)
        network.value = true
        advanceUntilIdle()
        assertEquals(1, model.requests)
    }

    @Test
    fun `the wait ends after about ten minutes with the connection's error`() = runTest {
        network.value = false
        start(Phone(listOf(done)))
        advanceUntilIdle()
        assertTrue((assertIs<Outcome.Failed>(outcome)).message.startsWith(AgentLoop.CONNECTION_DROPPED))
        assertEquals(listOf(true, false), waits)
        assertTrue(currentTime in 600_000..630_000, "$currentTime")
    }

    @Test
    fun `with a working network a dropped connection still gets three retries`() = runTest {
        val model = Phone(listOf(done)).apply { blocked = { true } }
        start(model)
        advanceUntilIdle()
        assertIs<Outcome.Failed>(outcome)
        assertEquals(emptyList(), waits)
        assertEquals(4, model.requests)
    }

    @Test
    fun `a server that needs no network isn't waited for`() = runTest {
        network.value = false
        val model = Phone(listOf(done), online = null)
        start(model)
        advanceUntilIdle()
        assertIs<Outcome.Failed>(outcome)
        assertEquals(emptyList(), waits)
        assertEquals(4, model.requests)
    }

    @Test
    fun `a server's error isn't a missing network`() = runTest {
        network.value = false
        val model = object : ChatModel {
            override val format = ApiFormat.OPENAI_CHAT
            override val online = network
            override fun stream(request: ChatRequest): Flow<ChatEvent> = flow { throw LlmException("Overloaded", httpStatus = 529, retryable = true) }
        }
        start(model)
        advanceUntilIdle()
        assertIs<Outcome.Failed>(outcome)
        assertEquals(emptyList(), waits)
    }

    @Test
    fun `a request that gets through ends the wait even if no network was reported`() = runTest {
        network.value = false
        val model = Phone(listOf(done))
        start(model)
        runCurrent()
        model.blocked = { false }
        advanceTimeBy(NetworkWait.ROUND_MS + 1)
        assertEquals(Outcome.Completed, outcome)
        assertEquals(listOf(true, false), waits)
    }

    @Test
    fun `a summary waits too, and says what it's doing again after`() = runTest {
        val summary = AssistantTurn("The user asked to go. The touch tool ran and said ok. " + "Nothing is left to do. ".repeat(20), emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null, usage = TokenUsage(900, 60))
        val model = Phone(listOf(calls, summary, done))
        val lossy = object : ChatModel by model {
            override fun stream(request: ChatRequest): Flow<ChatEvent> {
                if (model.answered == 1 && model.requests == 1) network.value = false
                return model.stream(request)
            }
        }
        start(lossy, CompactionSetup(500, "Summarise."))
        advanceTimeBy(3 * 60_000L)
        assertEquals(listOf(true), waits)
        network.value = true
        runCurrent()

        assertEquals(Outcome.Completed, outcome)
        assertEquals(1, events.count { it is AgentEvent.Compacted })
        val back = events.indexOf(AgentEvent.WaitingForNetwork(false))
        assertIs<AgentEvent.Compacting>(events[back + 1])
        assertEquals(1, tool.runs)
    }
}
