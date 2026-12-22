package dev.locus.core.agent

import dev.locus.core.llm.AnthropicChatModel
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Replies Anthropic bills but the adapter discards (`schema_enforcement_failed`, core/llm `AnthropicFailures`), through
 * the agent loop with the real adapter: their calls never run, nothing is stored, a few retries at most, and each
 * attempt is counted once. And the records the adapter puts on a turn are stored with it.
 */
class DiscardedReplyLoopTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("look it up")), 0)

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private class Lookup : Tool {
        var runs = 0
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("lookup", "Looks up", ObjectSchema().string("q", "What").build())
        override fun describe(args: JsonObject) = "lookup"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("found").also { runs++ }
    }

    /** Answers each POST with the next of [replies] (the last repeats); the Models API's GET is a 404. */
    private class Server(private val replies: List<Pair<Int, String>>) {
        var posts = 0
        val client = HttpClient(
            MockEngine { request ->
                if (request.method != HttpMethod.Post) return@MockEngine respond("", HttpStatusCode.NotFound)
                posts++
                val (status, body) = replies[minOf(posts, replies.size) - 1]
                respond(ByteReadChannel(body), HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, if (status == 200) "text/event-stream" else "application/json"))
            },
        )
    }

    private fun sse(vararg data: String) = data.joinToString("") { "data: $it\n\n" }

    private val start = """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[],"usage":{"input_tokens":1200,"output_tokens":1}}}"""

    /** A call that fit, then one that never did: the reply is discarded whole. */
    private val schemaFailed = sse(
        start,
        """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"q\":\"a\"}"}}""",
        """{"type":"content_block_stop","index":0}""",
        """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_2","name":"lookup","input":{}}}""",
        """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"q\":"}}""",
        """{"type":"message_delta","delta":{"stop_reason":"schema_enforcement_failed"},"usage":{"output_tokens":300}}""",
        """{"type":"message_stop"}""",
    )
    private val done = sse(
        start,
        """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Done."}}""",
        """{"type":"content_block_stop","index":0}""",
        """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}""",
        """{"type":"message_stop"}""",
    )

    private var ids = 0
    private fun loop(server: Server, tool: Lookup, store: Store, budget: RunBudget? = null) = AgentLoop(
        AnthropicChatModel(server.client, ProviderConfig("p", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"), "k"),
        ToolRegistry(listOf(tool)), { ToolPolicy.ALLOW }, { true }, store,
        AgentConfig(budget = budget, providerId = "p", model = "claude-opus-5-5"),
        ids = { "id${ids++}" },
    )

    private fun outcome(events: List<AgentEvent>) = (events.last() as AgentEvent.Finished).outcome

    @Test
    fun `a reply that never fit its schema runs nothing, stores nothing, and fails after three requests`() = runTest {
        val server = Server(listOf(200 to schemaFailed))
        val tool = Lookup()
        val store = Store()
        val budget = RunBudget(dev.locus.core.model.TaskBudget(tokens = 10_000_000))
        val events = loop(server, tool, store, budget).run(conversation, listOf(user)).toList()
        val failed = outcome(events) as Outcome.Failed
        assertEquals("schema_enforcement_failed", failed.error?.errorCode)
        assertEquals(LlmErrorText.Kind.SCHEMA_FAILED, failed.error?.text?.kind)
        assertTrue(failed.message.startsWith("claude-opus-5-5 couldn't write a tool call that fits the tool's format"), failed.message)
        assertEquals(3, server.posts)
        assertEquals(0, tool.runs)
        assertTrue(store.messages.none { it.role == Role.ASSISTANT || it.role == Role.TOOL }, store.messages.toString())
        // Each attempt is billed once, in full: its final usage, output included.
        val billed = events.filterIsInstance<AgentEvent.AttemptBilled>().map { it.usage }
        assertEquals(List(3) { TokenUsage(1200, 300) }, billed)
        assertEquals(3 * dev.locus.core.model.TaskBudget.budgetTokens(TokenUsage(1200, 300)), budget.meter().tokens)
    }

    @Test
    fun `success on the second try completes, the discarded attempt counted once`() = runTest {
        val server = Server(listOf(200 to schemaFailed, 200 to done))
        val tool = Lookup()
        val store = Store()
        val events = loop(server, tool, store).run(conversation, listOf(user)).toList()
        assertEquals(Outcome.Completed, outcome(events))
        assertEquals(2, server.posts)
        assertEquals(0, tool.runs)
        assertEquals(listOf(TokenUsage(1200, 300)), events.filterIsInstance<AgentEvent.AttemptBilled>().map { it.usage })
        assertEquals("Done.", store.messages.single { it.role == Role.ASSISTANT }.text)
    }

    @Test
    fun `a discarded reply after a server-side fallback is billed per model`() = runTest {
        val fellBack = schemaFailed.replace(
            """"usage":{"output_tokens":300}""",
            """"usage":{"output_tokens":300,"iterations":[{"type":"message","model":"claude-opus-5-5","input_tokens":1000,"output_tokens":40},{"type":"fallback_message","model":"claude-opus-4-8","input_tokens":1200,"output_tokens":300}]}""",
        )
        val events = loop(Server(listOf(200 to fellBack, 200 to done)), Lookup(), Store()).run(conversation, listOf(user)).toList()
        assertEquals(
            listOf("claude-opus-4-8" to TokenUsage(1200, 300), "claude-opus-5-5" to TokenUsage(1000, 40)),
            events.filterIsInstance<AgentEvent.AttemptBilled>().map { it.model to it.usage },
        )
    }

    @Test
    fun `half a call at the output limit is asked for again in smaller parts, with or without text`() = runTest {
        val call = listOf(
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"q\":\"half"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"output_tokens":300}}""",
            """{"type":"message_stop"}""",
        )
        val text = listOf(
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"Writing it."}}""",
            """{"type":"content_block_stop","index":0}""",
        )
        listOf(emptyList(), text).forEach { before ->
            val tool = Lookup()
            val store = Store()
            val cut = sse(*(listOf(start) + before + call).toTypedArray())
            val events = loop(Server(listOf(200 to cut, 200 to done)), tool, store).run(conversation, listOf(user)).toList()
            assertEquals(Outcome.Completed, outcome(events))
            assertEquals(0, tool.runs)
            assertTrue(store.messages.any { it.role == Role.USER && OutputLimit.CALL_NOTE in it.text })
            // Never ending: the same reply every time stops as cut off.
            val endless = loop(Server(listOf(200 to cut)), tool, Store()).run(conversation, listOf(user)).toList()
            assertEquals(Outcome.CutOff(paused = false), outcome(endless))
        }
    }

    @Test
    fun `a thinking recovery is stored on the turn that recovered`() = runTest {
        val mismatch = 400 to """{"type":"error","error":{"type":"invalid_request_error","message":"messages.1.content.0: Invalid `signature` in `thinking` block. The block is bound to a different conversation."}}"""
        val server = Server(listOf(mismatch, 200 to done))
        val store = Store()
        val earlier = listOf(
            Message("u0", "c", Role.USER, listOf(Part.Text("hi")), 0),
            Message(
                "a0", "c", Role.ASSISTANT, listOf(Part.Text("ok")), 0, format = ApiFormat.ANTHROPIC_MESSAGES,
                rawPayload = """[{"type":"thinking","thinking":"t","signature":"sig-0"},{"type":"text","text":"ok"}]""",
            ),
            user,
        )
        val events = loop(server, Lookup(), store).run(conversation, earlier).toList()
        assertEquals(Outcome.Completed, outcome(events))
        val reply = store.messages.single { it.role == Role.ASSISTANT }
        assertEquals(listOf(Part.ThinkingDropped("claude-opus-5-5")), reply.parts.filterIsInstance<Part.ThinkingDropped>())
        assertEquals("Done.", reply.text)
    }

    @Test
    fun `found tools are stored with an answered turn only, a thinking recovery with either`() {
        val found = Part.FoundTools(listOf(dev.locus.core.model.FoundTool("mcp__x__y", "Y", JsonObject(emptyMap()))))
        val dropped = Part.ThinkingDropped("claude-opus-5-5", byHand = true)
        val turn = dev.locus.core.llm.AssistantTurn(
            "ok", emptyList(), dev.locus.core.llm.StopReason.END_TURN, ApiFormat.ANTHROPIC_MESSAGES, "[]",
            turnEffort = Part.TurnEffort("high", "high"), strictContent = true, foundTools = found, thinkingDropped = dropped,
        )
        assertEquals(listOf(Part.TurnEffort("high", "high"), Part.StrictContent, found, dropped), TurnRecords.of(turn, unanswered = false))
        assertEquals(listOf(Part.StrictContent, dropped), TurnRecords.of(turn, unanswered = true))
    }
}
