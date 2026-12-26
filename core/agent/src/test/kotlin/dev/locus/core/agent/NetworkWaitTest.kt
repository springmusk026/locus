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
import kotlinx.coroutines.delay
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
        AgentLoop(model, ToolRegistry(listOf(tool)), { ToolPolicy.ALLOW }, { true }, Store, AgentConfig(compaction = compaction), { "id${ids++}" }, time = testScheduler.timeSource)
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
        advanceTimeBy(NetworkWait.ROUND.inWholeMilliseconds + 1)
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

    /** Starts every reply, then loses the network; it's back a minute later. */
    private fun TestScope.cutsOff(starts: () -> Boolean = { true }, otherwise: () -> AssistantTurn = { done }) = object : ChatModel {
        var cut = 0
        override val format = ApiFormat.OPENAI_CHAT
        override val online = network
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            if (!network.value) throw IOException("Unable to resolve host")
            if (!starts()) return@flow emit(ChatEvent.Completed(otherwise()))
            cut++
            emit(ChatEvent.TextDelta("Let me"))
            network.value = false
            backgroundScope.launch {
                delay(60_000)
                network.value = true
            }
            throw IOException("Software caused connection abort")
        }
    }

    @Test
    fun `replies cut off by a network that comes and goes are billed four times at most`() = runTest {
        val model = cutsOff()
        start(model).join()
        assertTrue(assertIs<Outcome.Failed>(outcome).message.startsWith(AgentLoop.CONNECTION_DROPPED))
        assertEquals(4, model.cut)
        assertEquals(4, events.count { it is AgentEvent.AttemptBilled })
        assertEquals(listOf(true, false, true, false, true, false), waits)
    }

    @Test
    fun `so are summaries`() = runTest {
        var step = 0
        // The first step answers; then the summary is cut off every time, and the step after it answers.
        var summarising = false
        val model = cutsOff(starts = { summarising }) { if (step++ == 0) calls.also { summarising = true } else done }
        val run = launch {
            AgentLoop(model, ToolRegistry(listOf(tool)), { ToolPolicy.ALLOW }, { true }, Store, AgentConfig(compaction = CompactionSetup(500, "Summarise.")), { "id${ids++}" }, time = testScheduler.timeSource)
                .run(conversation, listOf(user)).collect {
                    events += it
                    if (it is AgentEvent.CompactionFailed) summarising = false
                }
        }
        run.join()
        assertEquals(4, model.cut)
        assertEquals(4, events.count { it is AgentEvent.AttemptBilled && it.summary })
        assertEquals(Outcome.Completed, outcome)
    }

    @Test
    fun `tries that hang before they fail don't make the wait longer`() = runTest {
        network.value = false
        val model = object : ChatModel {
            override val format = ApiFormat.OPENAI_CHAT
            override val online = network
            override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
                delay(30_000)
                throw IOException("Failed to connect")
            }
        }
        val began = currentTime
        start(model)
        advanceUntilIdle()
        assertIs<Outcome.Failed>(outcome)
        assertEquals(listOf(true, false), waits)
        // Ten minutes, the try then out, and the three ordinary retries with their pauses.
        assertTrue(currentTime - began in 600_000..780_000, "$currentTime")
    }

    @Test
    fun `an error from the server ends the wait, and the next loss is told again`() = runTest {
        network.value = false
        val model = object : ChatModel {
            override val format = ApiFormat.OPENAI_CHAT
            override val online = network
            override fun stream(request: ChatRequest): Flow<ChatEvent> = flow { answer(++this@NetworkWaitTest.sent) }
            private suspend fun kotlinx.coroutines.flow.FlowCollector<ChatEvent>.answer(n: Int) = when (n) {
                1, 3 -> throw IOException("Unable to resolve host")
                2 -> throw LlmException("Overloaded", httpStatus = 529, retryable = true)
                else -> emit(ChatEvent.Completed(done))
            }
        }
        start(model)
        advanceUntilIdle()
        assertEquals(Outcome.Completed, outcome)
        assertEquals(listOf(true, false, true, false), waits)
        assertTrue(events.indexOf(AgentEvent.WaitingForNetwork(false)) < events.indexOfFirst { it is AgentEvent.Retrying })
    }

    private var sent = 0

    /** Answers the run's steps from [steps] and loses the network when the summary, written beside them, goes out. */
    private fun losesItsSummary(steps: List<AssistantTurn>, summary: AssistantTurn) = object : ChatModel {
        private val left = ArrayDeque(steps)
        private var lost = false
        override val format = ApiFormat.OPENAI_CHAT
        override val online = network
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            val summarises = request.messages.last().text == "Summarise."
            // The step beside it is on its way already, and still gets its reply.
            if (!summarises && !lost) delay(1_000)
            if (summarises && !lost) {
                lost = true
                network.value = false
            }
            if (!network.value && (summarises || left.size == 1)) throw IOException("Unable to resolve host")
            emit(ChatEvent.Completed(if (summarises) summary else left.removeFirst()))
        }
    }

    private fun touch(id: String, input: Int) = calls.copy(toolCalls = listOf(Part.ToolCall(id, "touch", "{}")), usage = TokenUsage(input, 50))
    private val background = CompactionSetup(1_000, prompt = "Summarise.", background = true)
    private val summary = AssistantTurn("The user asked to go. The touch tool ran and said ok. Nothing is left to do.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null, usage = TokenUsage(700, 40))

    @Test
    fun `the run says it waits when the summary it needs waits in the background`() = runTest {
        start(losesItsSummary(listOf(touch("a", 720), touch("b", 760), done), summary), background)
        advanceTimeBy(3 * 60_000L)
        assertEquals(AgentEvent.WaitingForNetwork(true), events.last())
        network.value = true
        runCurrent()

        assertEquals(Outcome.Completed, outcome)
        assertEquals(1, events.count { it is AgentEvent.Compacted })
        assertEquals(listOf(true, false), waits)
        assertIs<AgentEvent.Compacting>(events[events.indexOf(AgentEvent.WaitingForNetwork(false)) + 1])
    }

    @Test
    fun `a summary's wait and the next requests' share the ten minutes`() = runTest {
        start(losesItsSummary(listOf(touch("a", 720), touch("b", 760), done), summary), background)
        advanceUntilIdle()
        assertIs<Outcome.Failed>(outcome)
        assertEquals(1, events.count { it is AgentEvent.CompactionFailed })
        assertEquals(false, waits.last())
        assertTrue(currentTime in 600_000..720_000, "$currentTime")
    }
}
