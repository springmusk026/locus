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
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Billed attempts that failed partway (#529), compaction without reported usage (#528) and a tool failure with no
 * message (#526), from the December audit.
 */
class BilledAttemptsTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    /** Each request runs the next of [attempts]; the last one repeats. */
    private class Model(private val attempts: List<suspend kotlinx.coroutines.flow.FlowCollector<ChatEvent>.(ChatRequest) -> Unit>) : ChatModel {
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request
            attempts[minOf(requests.size, attempts.size) - 1].invoke(this, request)
        }
    }

    private fun done(text: String = "Done.", usage: TokenUsage? = TokenUsage(1_000, 100)) =
        ChatEvent.Completed(AssistantTurn(text, emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null, usage = usage))

    private val picture = ChatEvent.Picture("Q0FU")
    private fun billed(vararg events: ChatEvent) = AttemptSpend().apply { events.forEach(::seen) }.billed(ChatRequest("", listOf(user), emptyList())).map { it.usage.imageOutput }

    @Test
    fun `a picture of a request that broke off is said to be without a count, unless the provider gave one`() {
        assertEquals(listOf<Int?>(0), billed(picture), "nothing reported")
        assertEquals(listOf<Int?>(0), billed(ChatEvent.UsageSoFar(TokenUsage(100, 1)), picture), "it came after the report")
        assertEquals(listOf<Int?>(1_120), billed(picture, ChatEvent.UsageSoFar(TokenUsage(100, 1_200, imageOutput = 1_120), final = true, partial = true)))
        // The next request of the attempt has none.
        assertEquals(listOf(0, null), billed(picture, ChatEvent.UsageSoFar(TokenUsage(0, 0), final = true), ChatEvent.TextDelta("hi")))
    }

    private var ids = 0
    private fun loop(model: ChatModel, budget: RunBudget?, tools: List<Tool> = emptyList(), compaction: CompactionSetup? = null, store: Store = Store()) = AgentLoop(
        model, ToolRegistry(tools), { ToolPolicy.ALLOW }, { true }, store,
        AgentConfig(budget = budget, providerId = "p", model = "m", compaction = compaction),
        ids = { "id${ids++}" },
    )

    @Test
    fun `an attempt that broke after the provider reported its input is counted, and the retry too`() = runTest {
        val partial = TokenUsage(input = 150_000, output = 0)
        val model = Model(
            listOf(
                {
                    emit(ChatEvent.UsageSoFar(partial))
                    emit(ChatEvent.TextDelta("Half an ans"))
                    throw IOException("connection reset")
                },
                { emit(done()) },
            ),
        )
        val budget = RunBudget(TaskBudget(tokens = 10_000_000))
        val events = loop(model, budget).run(conversation, listOf(user)).toList()
        val billed = events.filterIsInstance<AgentEvent.AttemptBilled>().single()
        assertEquals(150_000, billed.usage.input)
        assertTrue(billed.usage.output > 0, "what streamed before the break is counted as output")
        assertEquals("p", billed.providerId)
        assertEquals(TaskBudget.budgetTokens(billed.usage) + TaskBudget.budgetTokens(TokenUsage(1_000, 100)), budget.meter().tokens)
    }

    @Test
    fun `a refusal before any answer isn't billed, and a stream that broke without usage is estimated`() = runTest {
        val refused = Model(listOf({ throw LlmException("busy", httpStatus = 503, retryable = true) }, { emit(done()) }))
        val budget = RunBudget(TaskBudget(tokens = 10_000_000))
        val events = loop(refused, budget).run(conversation, listOf(user)).toList()
        assertTrue(events.none { it is AgentEvent.AttemptBilled })
        assertEquals(TaskBudget.budgetTokens(TokenUsage(1_000, 100)), budget.meter().tokens)

        val dropped = Model(listOf({ emit(ChatEvent.TextDelta("x".repeat(400))); throw IOException("reset") }, { emit(done()) }))
        val estimated = loop(dropped, null).run(conversation, listOf(user)).toList().filterIsInstance<AgentEvent.AttemptBilled>().single().usage
        assertEquals(100, estimated.output)
        assertTrue(estimated.input > 0, "the request it sent is estimated")
    }

    @Test
    fun `a key that failed after reporting its input is counted when the next key answers`() = runTest {
        // A key pool moves to its next key when the first fails before anything streamed: one attempt, two requests.
        val first = TokenUsage(input = 80_000, output = 0)
        val model = Model(
            listOf {
                emit(ChatEvent.UsageSoFar(first))
                emit(ChatEvent.UsageSoFar(TokenUsage(input = 80_000, output = 0)))
                emit(done())
            },
        )
        val budget = RunBudget(TaskBudget(tokens = 10_000_000))
        val events = loop(model, budget).run(conversation, listOf(user)).toList()
        assertEquals(first, events.filterIsInstance<AgentEvent.AttemptBilled>().single().usage)
        assertEquals(TaskBudget.budgetTokens(first) + TaskBudget.budgetTokens(TokenUsage(1_000, 100)), budget.meter().tokens)
    }

    @Test
    fun `signed or encrypted reasoning isn't kept word for word after a summary`() {
        fun reply(raw: String?) = Message("a", "c", Role.ASSISTANT, listOf(Part.Text("ok")), 0, format = ApiFormat.OPENAI_CHAT, rawPayload = raw)
        val signed = """{"reasoning_replay":{"source":"openrouter.ai|anthropic/claude","details":[{"type":"reasoning.text","text":"t","signature":"sig"}]}}"""
        val encrypted = """{"reasoning_replay":{"source":"openrouter.ai|openai/gpt","details":[{"type":"reasoning.encrypted","data":"x"}]}}"""
        val plain = """{"reasoning_replay":{"source":"api.deepseek.com|deepseek-v4","field":"reasoning_content","text":"t"}}"""
        assertTrue(Compaction.keptAfterSummary(reply(null)))
        assertTrue(Compaction.keptAfterSummary(reply(plain)))
        assertTrue(!Compaction.keptAfterSummary(reply(signed)))
        assertTrue(!Compaction.keptAfterSummary(reply(encrypted)))
        assertTrue(Compaction.keptAfterSummary(user))
    }

    private class Big : Tool {
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("big", "test", ObjectSchema().build())
        override fun describe(args: JsonObject) = "big"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("y".repeat(40_000))
    }

    @Test
    fun `a server that reports no usage is still compacted at the threshold`() = runTest {
        // Every reply calls a tool whose result is ~10k tokens; the server never says what a request used.
        var steps = 0
        val model = Model(
            listOf { request ->
                if (request.messages.last().text.contains("Summarise")) {
                    emit(ChatEvent.Completed(AssistantTurn("Summary of the work so far: read the big file several times.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null)))
                } else if (++steps > 8) {
                    emit(done(usage = null))
                } else {
                    val n = request.messages.size
                    emit(ChatEvent.Completed(AssistantTurn("", listOf(Part.ToolCall("call$n", "big", "{}")), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null)))
                }
            },
        )
        val events = loop(model, null, listOf(Big()), CompactionSetup(40_000, prompt = "Summarise the chat."))
            .run(conversation, listOf(user)).toList()
        assertTrue(events.any { it is AgentEvent.Compacted }, "the estimate reached the threshold")
    }

    private class Silent : Tool {
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("silent", "test", ObjectSchema().build())
        override fun describe(args: JsonObject) = "silent"
        override suspend fun execute(args: JsonObject): ToolResult = throw ToolException("")
    }

    @Test
    fun `a tool that fails with no message still says it failed`() = runTest {
        val store = Store()
        val model = Model(
            listOf(
                { emit(ChatEvent.Completed(AssistantTurn("", listOf(Part.ToolCall("c1", "silent", "{}")), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null))) },
                { emit(done()) },
            ),
        )
        loop(model, null, listOf(Silent()), store = store).run(conversation, listOf(user)).toList()
        val result = store.messages.flatMap { it.toolResults }.single()
        assertTrue(result.isError)
        assertEquals(AgentLoop.TOOL_FAILED_SILENTLY, result.content)
    }
}
