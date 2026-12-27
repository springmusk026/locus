package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.GeminiChatModel
import dev.locus.core.llm.KeyPool
import dev.locus.core.llm.KeyPoolChatModel
import dev.locus.core.llm.OpenAiResponsesModel
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Failed and uncounted replies in costs and budgets (#858): a failed request's final bill through the real adapters
 * into the task budget, key pools, and replies that came without usage, counted from Locus's estimate in the budget
 * only (never in the stored reply or the usage records).
 */
class UnreportedUsageTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)
    private val request = ChatRequest("system ".repeat(100), listOf(user), emptyList())

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private class Work : Tool {
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("work", "test", ObjectSchema().build())
        override fun describe(args: JsonObject) = "work"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("ok")
    }

    /** Replies [steps] times with a call (then a final answer), each without usage unless [usage] says otherwise. */
    private class Silent(private val steps: Int, private val usage: TokenUsage? = null) : ChatModel {
        var requests = 0
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            val n = ++requests
            if (request.messages.last().text.contains("Summarise")) {
                emit(ChatEvent.Completed(AssistantTurn("Summary of the work so far: the work tool ran several times and returned long results.", emptyList(), StopReason.END_TURN, format, null, usage = usage)))
                return@flow
            }
            val calls = if (n <= steps) listOf(Part.ToolCall("call$n", "work", "{}")) else emptyList()
            emit(ChatEvent.TextDelta("Working on it."))
            emit(ChatEvent.Completed(AssistantTurn("Working on it.", calls, if (calls.isEmpty()) StopReason.END_TURN else StopReason.TOOL_USE, format, null, usage = usage)))
        }
    }

    private var ids = 0
    private fun loop(model: ChatModel, budget: RunBudget?, store: Store = Store(), gate: BudgetGate? = null, compaction: CompactionSetup? = null) = AgentLoop(
        model, ToolRegistry(listOf(Work())), { ToolPolicy.ALLOW }, { true }, store,
        AgentConfig(budget = budget, budgetGate = gate, providerId = "p", model = "m", compaction = compaction, maxRetries = 3),
        ids = { "id${ids++}" },
    )

    /** A server answering the POSTs with [bodies] in turn (the last one repeats), as SSE. */
    private class Server(private val bodies: List<String>) {
        var posts = 0
        val client = HttpClient(
            MockEngine { req ->
                if (req.method != HttpMethod.Post) return@MockEngine respond("", HttpStatusCode.NotFound)
                val body = bodies[minOf(posts++, bodies.lastIndex)]
                respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
    }

    private fun sse(vararg data: String) = data.joinToString("") { "data: $it\n\n" }

    // ---- AttemptSpend -----------------------------------------------------------------------------------------------

    @Test
    fun `a final report closes its request - counted when the next key completes, and a later break is estimated on its own`() {
        val bill = TokenUsage(5_000, 400)
        val completes = AttemptSpend().apply { seen(ChatEvent.UsageSoFar(bill, final = true)) }
        assertEquals(listOf(Billed(bill)), completes.abandoned(request))

        val breaks = AttemptSpend().apply {
            seen(ChatEvent.UsageSoFar(bill, final = true))
            seen(ChatEvent.TextDelta("x".repeat(40)))
        }
        val billed = breaks.billed(request)
        assertEquals(2, billed.size)
        assertEquals(Billed(bill), billed[0])
        assertEquals(UsageEstimate.of(request, 40), billed[1].usage)
        assertNull(billed[1].reported, "wholly estimated")
    }

    @Test
    fun `a report of no tokens is estimated, an open one raised to what streamed, and a final one replaces its first`() {
        val none = AttemptSpend().apply {
            seen(ChatEvent.TextDelta("x".repeat(8)))
            seen(ChatEvent.UsageSoFar(TokenUsage(0, 0), final = true))
        }
        assertEquals(listOf(Billed(UsageEstimate.of(request, 8), reported = null)), none.billed(request))
        assertEquals(listOf(Billed(UsageEstimate.of(request, 8), reported = null)), none.abandoned(request))

        val first = TokenUsage(900, 0)
        val open = AttemptSpend().apply {
            seen(ChatEvent.UsageSoFar(first))
            seen(ChatEvent.TextDelta("x".repeat(400)))
        }
        assertEquals(listOf(Billed(TokenUsage(900, 100), reported = first)), open.billed(request))
        assertEquals(emptyList(), open.abandoned(request), "an open report is the completing request's own")

        val replaced = AttemptSpend().apply {
            seen(ChatEvent.UsageSoFar(first))
            seen(ChatEvent.TextDelta("x".repeat(400)))
            seen(ChatEvent.UsageSoFar(TokenUsage(900, 320), final = true))
        }
        assertEquals(listOf(Billed(TokenUsage(900, 320))), replaced.billed(request))
    }

    @Test
    fun `a charge is dropped when more streamed than it covers`() {
        val report = TokenUsage(900, 10, chargedUsd = 0.02)
        fun streamed(length: Int) = AttemptSpend().apply {
            seen(ChatEvent.UsageSoFar(report))
            seen(ChatEvent.TextDelta("x".repeat(length)))
        }.billed(request).single().usage
        assertEquals(report, streamed(8))
        assertEquals(TokenUsage(900, 100), streamed(400))
    }

    @Test
    fun `a partial final report is raised to what streamed, and the raise is estimated`() {
        // Gemini's first count has only the prompt; 400 characters stream, then the connection drops.
        val first = TokenUsage(900, 0)
        val short = AttemptSpend().apply {
            seen(ChatEvent.UsageSoFar(first))
            seen(ChatEvent.TextDelta("x".repeat(400)))
            seen(ChatEvent.UsageSoFar(first, final = true, partial = true))
        }
        val raised = listOf(Billed(TokenUsage(900, 100), reported = first))
        assertEquals(raised, short.billed(request))
        assertEquals(raised, short.abandoned(request), "also when another key then answered")

        // A later count with more than what streamed (thinking) stays as reported.
        val thinking = TokenUsage(900, 320, reasoning = 300)
        val long = AttemptSpend().apply {
            seen(ChatEvent.TextDelta("x".repeat(400)))
            seen(ChatEvent.UsageSoFar(thinking, final = true, partial = true))
        }
        assertEquals(listOf(Billed(thinking)), long.billed(request))
    }

    @Test
    fun `two keys that reported before the third answered are both counted`() {
        val spend = AttemptSpend().apply {
            seen(ChatEvent.UsageSoFar(TokenUsage(800, 0)))
            seen(ChatEvent.UsageSoFar(TokenUsage(810, 30), final = true))
            seen(ChatEvent.UsageSoFar(TokenUsage(820, 0)))
        }
        // The first gave way to the second, whose final bill closed it; the third's open report is the completing one's.
        assertEquals(listOf(Billed(TokenUsage(810, 30))), spend.abandoned(request))
    }

    // ---- Through the adapters ---------------------------------------------------------------------------------------

    @Test
    fun `a Gemini MALFORMED_FUNCTION_CALL retried is counted once, with its whole bill`() = runTest {
        val first = """{"candidates":[{"content":{"role":"model","parts":[{"text":"Let me"}]}}],"usageMetadata":{"promptTokenCount":900}}"""
        val malformed = """{"candidates":[{"finishReason":"MALFORMED_FUNCTION_CALL"}],"usageMetadata":{"promptTokenCount":900,"candidatesTokenCount":20,"thoughtsTokenCount":300}}"""
        val answer = """{"candidates":[{"content":{"role":"model","parts":[{"text":"Done."}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":1000,"candidatesTokenCount":50}}"""
        val server = Server(listOf(sse(first, malformed), sse(answer)))
        val config = ProviderConfig("p", "Gemini", ApiFormat.GEMINI, "https://proxy.example/v1beta", "gemini-3-pro", effort = "high")
        val budget = RunBudget(TaskBudget(tokens = 10_000_000))
        val events = loop(GeminiChatModel(server.client, config, "key"), budget).run(conversation, listOf(user)).toList()
        assertIs<Outcome.Completed>((events.last() as AgentEvent.Finished).outcome)
        val billed = TokenUsage(900, 320, reasoning = 300)
        assertEquals(listOf(billed), events.filterIsInstance<AgentEvent.AttemptBilled>().map { it.usage })
        assertEquals(TaskBudget.budgetTokens(billed) + TaskBudget.budgetTokens(TokenUsage(1000, 50)), budget.meter().tokens)
        assertEquals(0, budget.meter().estimatedTokens)
    }

    private val responses = ProviderConfig("p", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6-astra", effort = "high")
    private val created = """{"type":"response.created","response":{"id":"resp_1","status":"in_progress","output":[],"usage":null}}"""
    private val completed =
        """{"type":"response.completed","response":{"id":"resp_2","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Done."}]}],"usage":{"input_tokens":1000,"output_tokens":50}}}"""

    @Test
    fun `a Responses incomplete reply without text is counted from its usage`() = runTest {
        val usage = """{"input_tokens":5000,"output_tokens":4000,"output_tokens_details":{"reasoning_tokens":4000}}"""
        val incomplete = """{"type":"response.incomplete","response":{"id":"resp_1","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[],"usage":$usage}}"""
        val budget = RunBudget(TaskBudget(tokens = 10_000_000))
        val events = loop(OpenAiResponsesModel(Server(listOf(sse(created, incomplete))).client, responses, "sk"), budget).run(conversation, listOf(user)).toList()
        assertIs<Outcome.Failed>((events.last() as AgentEvent.Finished).outcome)
        val billed = TokenUsage(5000, 4000, reasoning = 4000)
        assertEquals(listOf(billed), events.filterIsInstance<AgentEvent.AttemptBilled>().map { it.usage })
        assertEquals(TaskBudget.budgetTokens(billed), budget.meter().tokens)
        assertEquals(0, budget.meter().estimatedTokens)
    }

    @Test
    fun `a Responses incomplete reply without text or usage is counted from an estimate`() = runTest {
        val incomplete = """{"type":"response.incomplete","response":{"id":"resp_1","status":"incomplete","incomplete_details":null,"output":[],"usage":null}}"""
        val budget = RunBudget(TaskBudget(tokens = 10_000_000))
        val server = Server(listOf(sse(created, incomplete), sse(created, completed)))
        val events = loop(OpenAiResponsesModel(server.client, responses, "sk"), budget).run(conversation, listOf(user)).toList()
        assertIs<Outcome.Completed>((events.last() as AgentEvent.Finished).outcome)
        assertEquals(2, server.posts, "retried: it gave no reason")
        val estimate = events.filterIsInstance<AgentEvent.AttemptBilled>().single().usage
        assertTrue(estimate.input > 0 && estimate.output == 0, "the request it sent is estimated: $estimate")
        assertEquals(TaskBudget.budgetTokens(estimate) + TaskBudget.budgetTokens(TokenUsage(1000, 50)), budget.meter().tokens)
        assertEquals(TaskBudget.budgetTokens(estimate), budget.meter().estimatedTokens)
    }

    @Test
    fun `a key that failed with its bill before the next key answered is counted`() = runTest {
        val usage = """{"input_tokens":5000,"output_tokens":0}"""
        val limited = """{"type":"response.failed","response":{"id":"resp_1","status":"failed","error":{"code":"rate_limit_exceeded","message":"Rate limit reached"},"usage":$usage}}"""
        val server = Server(listOf(sse(created, limited), sse(created, completed)))
        val pool = KeyPoolChatModel(ApiFormat.OPENAI_RESPONSES, "p", listOf("k1", "k2"), KeyPool()) { key -> OpenAiResponsesModel(server.client, responses, key) }
        val budget = RunBudget(TaskBudget(tokens = 10_000_000))
        val events = loop(pool, budget).run(conversation, listOf(user)).toList()
        assertIs<Outcome.Completed>((events.last() as AgentEvent.Finished).outcome)
        assertEquals(2, server.posts)
        assertEquals(listOf(TokenUsage(5000, 0)), events.filterIsInstance<AgentEvent.AttemptBilled>().map { it.usage })
        assertEquals(TaskBudget.budgetTokens(TokenUsage(5000, 0)) + TaskBudget.budgetTokens(TokenUsage(1000, 50)), budget.meter().tokens)
    }

    // ---- Replies without usage --------------------------------------------------------------------------------------

    @Test
    fun `a server that never reports usage still reaches the token budget`() = runTest {
        val budget = RunBudget(TaskBudget(tokens = 300))
        val asked = mutableListOf<BudgetLimit>()
        val store = Store()
        val events = loop(Silent(steps = 50), budget, store, BudgetGate { _, limit -> asked += limit; false })
            .run(conversation.copy(systemPrompt = "Be helpful. ".repeat(40)), listOf(user)).toList()
        assertEquals(listOf(BudgetLimit.TOKENS), asked)
        assertIs<Outcome.BudgetStopped>((events.last() as AgentEvent.Finished).outcome)
        val meter = budget.meter()
        assertTrue(meter.tokens >= 300)
        assertEquals(meter.tokens, meter.estimatedTokens, "every figure is Locus's estimate")
        // The stored replies and the usage records keep only what the provider reported: nothing.
        assertTrue(store.messages.filter { it.role == Role.ASSISTANT }.all { it.usage == null })
        assertTrue(events.none { it is AgentEvent.AttemptBilled })
        val estimated = events.filterIsInstance<AgentEvent.UsageEstimated>()
        assertEquals(store.messages.count { it.role == Role.ASSISTANT }, estimated.size)
        assertEquals(meter.tokens, estimated.sumOf { TaskBudget.budgetTokens(it.usage) })
    }

    @Test
    fun `a reply whose usage says nothing is estimated too, and one with usage isn't`() = runTest {
        val zero = RunBudget(TaskBudget(tokens = 10_000_000))
        val events = loop(Silent(steps = 0, usage = TokenUsage(0, 0)), zero).run(conversation, listOf(user)).toList()
        val estimate = events.filterIsInstance<AgentEvent.UsageEstimated>().single().usage
        assertTrue(estimate.input > 0 && estimate.output > 0, "$estimate")
        assertEquals(TaskBudget.budgetTokens(estimate), zero.meter().estimatedTokens)
        assertEquals(TokenUsage(0, 0), events.filterIsInstance<AgentEvent.MessageAppended>().single().message.usage)

        val reported = RunBudget(TaskBudget(tokens = 10_000_000))
        val ok = loop(Silent(steps = 0, usage = TokenUsage(1000, 10)), reported).run(conversation, listOf(user)).toList()
        assertTrue(ok.none { it is AgentEvent.UsageEstimated })
        assertEquals(TaskBudget.budgetTokens(TokenUsage(1000, 10)), reported.meter().tokens)
        assertEquals(0, reported.meter().estimatedTokens)
    }

    private class Big : Tool {
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("work", "test", ObjectSchema().build())
        override fun describe(args: JsonObject) = "work"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("y".repeat(40_000))
    }

    @Test
    fun `a summary without usage is counted from its estimate once, and not stored as usage`() = runTest {
        val budget = RunBudget(TaskBudget(tokens = 100_000_000))
        val model = Silent(steps = 8)
        val events = AgentLoop(
            model, ToolRegistry(listOf(Big())), { ToolPolicy.ALLOW }, { true }, Store(),
            AgentConfig(budget = budget, providerId = "p", model = "m", compaction = CompactionSetup(40_000, prompt = "Summarise the chat.")),
            ids = { "id${ids++}" },
        ).run(conversation, listOf(user)).toList()
        val compacted = events.filterIsInstance<AgentEvent.Compacted>()
        assertTrue(compacted.isNotEmpty(), "the estimate reached the threshold")
        assertTrue(compacted.all { it.usage == null }, "the usage records get what was reported: nothing")
        val estimated = events.filterIsInstance<AgentEvent.UsageEstimated>()
        // One estimate per request: every reply, and each summary.
        assertEquals(model.requests, estimated.size)
        assertEquals(budget.meter().tokens, estimated.sumOf { TaskBudget.budgetTokens(it.usage) })
        assertEquals(budget.meter().tokens, budget.meter().estimatedTokens)
    }

    // ---- The meter --------------------------------------------------------------------------------------------------

    @Test
    fun `the meter keeps estimated tokens apart from reported ones`() {
        val budget = RunBudget(TaskBudget(tokens = 200_000))
        budget.record(TokenUsage(30_000, 1_000), "p", "m")
        budget.record(TokenUsage(5_000, 500), "p", "m", reported = null)
        budget.record(TokenUsage(2_000, 300), "p", "m", reported = TokenUsage(2_000, 100))
        val m = budget.meter()
        assertEquals(31_000L + 5_500 + 2_300, m.tokens)
        assertEquals(5_500L + 200, m.estimatedTokens)
        assertEquals("~38k / 200k", BudgetText.chip(m))
        assertEquals("about 38k of 200k tokens used", BudgetText.spokenChip(m))
        assertTrue(BudgetText.used(m).startsWith("about 38k tokens"), BudgetText.used(m))

        val reported = RunBudget(TaskBudget(tokens = 200_000)).apply { record(TokenUsage(38_000, 0), "p", "m") }.meter()
        assertEquals("38k / 200k", BudgetText.chip(reported))
        assertEquals("38k of 200k tokens used", BudgetText.spokenChip(reported))
        assertTrue(BudgetText.used(reported).startsWith("38k tokens"))
    }

    @Test
    fun `an estimate is priced toward the cost limit when the prices are known`() {
        val price = dev.locus.core.model.ModelPrice(input = 1.0, output = 2.0)
        val budget = RunBudget(TaskBudget(costUsd = 1.0), price = { _, _, _ -> price }, costKnown = true)
        budget.record(TokenUsage(1_000_000, 0), "p", "m", reported = null)
        assertEquals(BudgetLimit.COST, budget.exceeded())
        assertEquals("~$1.00 / $1.00", BudgetText.chip(budget.meter()))
    }
}
