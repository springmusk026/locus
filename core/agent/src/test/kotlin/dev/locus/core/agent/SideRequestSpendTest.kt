package dev.locus.core.agent

import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.OpenAiChatModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.Role
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.content.TextContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a task is billed beside its finished replies (summaries, safety reviews, a reply the user stopped), in its
 * budget (#858): every one the
 * provider billed counts exactly once, also when it failed and was sent again. Scripted HTTP through the real client,
 * so what the server says it billed is compared with what the budget holds.
 */
class SideRequestSpendTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)
    private val config = ProviderConfig("p", "Server", ApiFormat.OPENAI_CHAT, "https://llm.test/v1", "m")

    private class Store : TranscriptStore {
        override suspend fun append(message: Message) = Unit
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private class Work(private val result: String) : Tool {
        override val risk = ToolRisk.WRITE
        override val spec = ToolSpec("work", "test", ObjectSchema().build())
        override fun describe(args: JsonObject) = "work"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult(result)
    }

    /** Answers summary requests from [summaries] and the others from [steps], in order. */
    private class Server(steps: List<String>, summaries: List<String>) {
        private val steps = ArrayDeque(steps)
        private val summaries = ArrayDeque(summaries)
        val left: Int get() = steps.size + summaries.size
        val client = HttpClient(
            MockEngine { req ->
                if (req.method != HttpMethod.Post) return@MockEngine respond("", HttpStatusCode.NotFound)
                val summary = PROMPT in (req.body as TextContent).text
                val body = synchronized(this) { (if (summary) this@Server.summaries else this@Server.steps).removeFirst() }
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            },
        )
    }

    private fun usage(u: TokenUsage) = """data: {"choices":[],"usage":{"prompt_tokens":${u.input},"completion_tokens":${u.output}}}""" + "\n\n"
    private fun text(text: String, u: TokenUsage) = """data: {"choices":[{"delta":{"content":"$text"},"finish_reason":"stop"}]}""" + "\n\n" + usage(u) + "data: [DONE]\n\n"
    private fun call(id: String, u: TokenUsage) =
        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","function":{"name":"work","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""" + "\n\n" + usage(u) + "data: [DONE]\n\n"

    /** Billed in full, then an error instead of the end. */
    private fun billedFailure(u: TokenUsage) =
        """data: {"choices":[{"delta":{"content":"The work"},"finish_reason":"stop"}]}""" + "\n\n" + usage(u) + """data: {"error":{"message":"The server had an error","code":503}}""" + "\n\n"

    /** Some text, then the connection ends: no usage ever comes. */
    private val cutOff = """data: {"choices":[{"delta":{"content":"The work tool ran"}}]}""" + "\n\n"

    private var ids = 0
    private fun loop(server: Server, budget: RunBudget, setup: CompactionSetup? = null, reviewer: ReviewerSetup? = null) = AgentLoop(
        OpenAiChatModel(server.client, config, "k"), ToolRegistry(listOf(Work("ok"))), { if (reviewer != null) ToolPolicy.ASK else ToolPolicy.ALLOW }, { true }, Store(),
        AgentConfig(budget = budget, providerId = "p", model = "m", compaction = setup, reviewer = reviewer, maxRetries = 3),
        ids = { "id${ids++}" },
    )

    private fun tokens(vararg billed: TokenUsage) = billed.sumOf { TaskBudget.budgetTokens(it) }

    private val first = TokenUsage(500, 20)
    private val second = TokenUsage(850, 30)
    private val failed = TokenUsage(870, 60)
    private val summary = TokenUsage(880, 40)
    private val last = TokenUsage(200, 10)

    @Test
    fun `a summary attempt that failed after it was billed is counted once, with the one that worked`() = runTest {
        val server = Server(listOf(call("a", first), call("b", second), text("Done.", last)), listOf(billedFailure(failed), text(SUMMARY, summary)))
        val budget = RunBudget(TaskBudget(tokens = 1_000_000))
        val events = loop(server, budget, CompactionSetup(1_000, PROMPT)).run(conversation, listOf(user)).toList()

        assertIs<Outcome.Completed>((events.last() as AgentEvent.Finished).outcome)
        assertEquals(0, server.left)
        assertEquals(1, events.count { it is AgentEvent.Compacted })
        assertEquals(tokens(first, second, failed, summary, last), budget.meter().tokens)
        assertEquals(0, budget.meter().estimatedTokens)
        val billed = events.filterIsInstance<AgentEvent.AttemptBilled>().single()
        assertEquals(failed, billed.usage)
        assertTrue(billed.summary, "filed as a summary, not as a reply")
    }

    @Test
    fun `a summary attempt cut off without usage is counted as a marked estimate`() = runTest {
        val server = Server(listOf(call("a", first), call("b", second), text("Done.", last)), listOf(cutOff, text(SUMMARY, summary)))
        val budget = RunBudget(TaskBudget(tokens = 1_000_000))
        val events = loop(server, budget, CompactionSetup(1_000, PROMPT)).run(conversation, listOf(user)).toList()

        val billed = events.filterIsInstance<AgentEvent.AttemptBilled>().single()
        assertTrue(billed.usage.input > 0 && billed.usage.output > 0, "$billed")
        assertEquals(billed.usage.context, billed.usage.estimated, "all of it is Locus's estimate")
        assertEquals(tokens(first, second, summary, last) + tokens(billed.usage), budget.meter().tokens)
        assertEquals(tokens(billed.usage), budget.meter().estimatedTokens)
    }

    @Test
    fun `a summary that can't be used is counted, and reaches the usage records`() = runTest {
        val server = Server(listOf(call("a", first), call("b", second), text("Done.", last)), listOf(text("No.", summary)))
        val budget = RunBudget(TaskBudget(tokens = 1_000_000))
        val events = loop(server, budget, CompactionSetup(1_000, PROMPT)).run(conversation, listOf(user)).toList()

        assertEquals(1, events.count { it is AgentEvent.CompactionFailed })
        assertEquals(listOf<TokenUsage?>(summary), events.filterIsInstance<AgentEvent.SummaryUnused>().map { it.usage })
        assertEquals(tokens(first, second, summary, last), budget.meter().tokens)
    }

    @Test
    fun `safety reviews count toward the task's budget, and can reach its limit`() = runTest {
        val review = TokenUsage(1_200, 25)
        val reviewer = ToolReviewer { ctx ->
            ctx.spent("p", Billed(review, "r"))
            ReviewVerdict(Verdict.ALLOW, "you asked for it", "r", usage = review)
        }
        fun server() = Server(listOf(call("a", first), text("Done.", last)), emptyList())
        val setup = ReviewerSetup(reviewer, ReviewerMode.REVIEW_ASKS)
        val budget = RunBudget(TaskBudget(tokens = 1_000_000))
        loop(server(), budget, reviewer = setup).run(conversation, listOf(user)).toList()
        assertEquals(tokens(first, review, last), budget.meter().tokens)

        val small = RunBudget(TaskBudget(tokens = 1_000))
        val events = loop(server(), small, reviewer = setup).run(conversation, listOf(user)).toList()
        assertIs<Outcome.BudgetStopped>((events.last() as AgentEvent.Finished).outcome)
    }

    /** A model that says [said], after [first] when the provider reports the prompt at once, then is still going. */
    private class Endless(private val first: TokenUsage?, private val said: String) : ChatModel {
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            first?.let { emit(ChatEvent.UsageSoFar(it)) }
            if (said.isNotEmpty()) emit(ChatEvent.TextDelta(said))
            awaitCancellation()
        }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.stopped(model: ChatModel, budget: RunBudget): List<AgentEvent.AttemptBilled> {
        val told = mutableListOf<AgentEvent.AttemptBilled>()
        val config = AgentConfig(budget = budget, providerId = "p", model = "m", onStopped = { kotlinx.coroutines.yield(); told += it })
        val loop = AgentLoop(model, ToolRegistry(emptyList()), { ToolPolicy.ALLOW }, { true }, Store(), config, ids = { "id${ids++}" })
        val job = launch { loop.run(conversation, listOf(user)).collect {} }
        testScheduler.runCurrent()
        job.cancelAndJoin()
        return told
    }

    @Test
    fun `a reply the user stops is counted once - the prompt as reported, what it wrote as an estimate`() = runTest {
        val budget = RunBudget(TaskBudget(tokens = 1_000_000))
        val told = stopped(Endless(TokenUsage(9_000, 1), "x".repeat(400)), budget).single()
        assertEquals(TokenUsage(9_000, 100, estimated = 99), told.usage)
        assertEquals(tokens(TokenUsage(9_000, 100)), budget.meter().tokens)
        assertEquals(99, budget.meter().estimatedTokens)
    }

    @Test
    fun `a stopped reply without any usage is a marked estimate, and one that hadn't started costs nothing`() = runTest {
        val budget = RunBudget(TaskBudget(tokens = 1_000_000))
        val told = stopped(Endless(null, "x".repeat(400)), budget).single()
        assertEquals(told.usage.context, told.usage.estimated)
        assertEquals(tokens(told.usage), budget.meter().tokens)

        val quiet = RunBudget(TaskBudget(tokens = 1_000_000))
        assertTrue(stopped(Endless(null, ""), quiet).isEmpty())
        assertEquals(0, quiet.meter().tokens)
    }

    @Test
    fun `an attempt's logged usage marks only what Locus estimated`() {
        assertEquals(0, Billed(TokenUsage(900, 320)).logged.estimated)
        assertEquals(100, Billed(TokenUsage(900, 100), reported = TokenUsage(900, 0)).logged.estimated)
        val request = ChatRequest("system", listOf(user), emptyList())
        val whole = Billed(UsageEstimate.of(request, 40), reported = null).logged
        assertEquals(whole.context, whole.estimated)
    }

    private companion object {
        const val PROMPT = "Summarise the chat now."
        const val SUMMARY = "Summary of the work so far: the work tool ran twice and returned ok both times, nothing is left open."
    }
}
