package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Stop reasons whose reply isn't used ([AnthropicFailures.discarded]): `schema_enforcement_failed`, and an unknown
 * one with tool calls. Half a call at an early stop, and the data retention 400.
 */
class DiscardedRepliesTest {
    private val request = ChatRequest("sys", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())

    private fun model(client: io.ktor.client.HttpClient, baseUrl: String = "https://api.anthropic.com") =
        AnthropicChatModel(client, ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, baseUrl, "claude-opus-5-5"), "k")

    private val start = """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[],"usage":{"input_tokens":1200,"output_tokens":1}}}"""
    private fun toolStart(i: Int, id: String) = """{"type":"content_block_start","index":$i,"content_block":{"type":"tool_use","id":"$id","name":"lookup","input":{}}}"""
    private fun toolArgs(i: Int, json: String) = """{"type":"content_block_delta","index":$i,"delta":{"type":"input_json_delta","partial_json":${JsonPrimitive(json)}}}"""
    private fun stop(i: Int) = """{"type":"content_block_stop","index":$i}"""
    private fun text(i: Int, words: String) = listOf(
        """{"type":"content_block_start","index":$i,"content_block":{"type":"text","text":""}}""",
        """{"type":"content_block_delta","index":$i,"delta":{"type":"text_delta","text":"$words"}}""",
        stop(i),
    )
    private fun end(reason: String) = listOf(
        """{"type":"message_delta","delta":{"stop_reason":"$reason"},"usage":{"output_tokens":300}}""",
        """{"type":"message_stop"}""",
    )

    /** Streams [events] and returns what was emitted and what was thrown. */
    private suspend fun run(vararg events: String): Pair<List<ChatEvent>, Throwable?> {
        val server = ScriptedServer(listOf(200 to anthropicSse(*events)))
        var thrown: Throwable? = null
        val emitted = model(server.client).stream(request).catch { thrown = it }.toList()
        return emitted to thrown
    }

    @Test
    fun `schema enforcement failed is thrown, never completed, after its whole bill`() = runTest {
        val cases = listOf(
            // The call that never fit stays open.
            listOf(start, toolStart(0, "toolu_1"), toolArgs(0, """{"q":""")) + end("schema_enforcement_failed"),
            // A complete call before it.
            listOf(start, toolStart(0, "toolu_1"), toolArgs(0, """{"q":"a"}"""), stop(0), toolStart(1, "toolu_2"), toolArgs(1, """{"n":""")) + end("schema_enforcement_failed"),
            // Text only.
            listOf(start) + text(0, "Let me look.") + end("schema_enforcement_failed"),
        )
        cases.forEach { events ->
            val (emitted, thrown) = run(*events.toTypedArray())
            val e = thrown as LlmException
            assertEquals(AnthropicFailures.SCHEMA_ENFORCEMENT_FAILED, e.errorCode)
            assertTrue(e.retryable)
            assertEquals(LlmErrorText(LlmErrorText.Kind.SCHEMA_FAILED, listOf("claude-opus-5-5")), e.text)
            assertEquals(e.text!!.english, e.message)
            assertTrue(emitted.none { it is ChatEvent.Completed })
            val final = emitted.filterIsInstance<ChatEvent.UsageSoFar>().last()
            assertTrue(final.final)
            assertEquals(TokenUsage(1200, 300), final.usage)
            assertEquals(1, emitted.count { it is ChatEvent.UsageSoFar && it.final })
        }
    }

    @Test
    fun `an unknown stop reason with calls is discarded, without calls it's an ordinary end`() = runTest {
        val (_, thrown) = run(*(listOf(start, toolStart(0, "toolu_1"), toolArgs(0, """{"q":"a"}"""), stop(0)) + end("new_reason_2027")).toTypedArray())
        val e = thrown as LlmException
        assertEquals(AnthropicFailures.UNKNOWN_STOP_REASON, e.errorCode)
        assertTrue(e.retryable)
        assertEquals(LlmErrorText(LlmErrorText.Kind.UNKNOWN_STOP, listOf("Anthropic", "new_reason_2027")), e.text)
        assertEquals(
            "Anthropic ended the reply in a way Locus doesn't know (new_reason_2027), so its tool calls weren't run. Try again, or pick another model.",
            e.message,
        )

        val (emitted, none) = run(*(listOf(start) + text(0, "Hello") + end("new_reason_2027")).toTypedArray())
        assertEquals(null, none)
        assertEquals(StopReason.OTHER, (emitted.last() as ChatEvent.Completed).turn.stopReason)
        // Known reasons and a missing one stay as they were.
        val (known, _) = run(*(listOf(start, toolStart(0, "toolu_1"), toolArgs(0, """{"q":"a"}"""), stop(0)) + end("tool_use")).toTypedArray())
        assertEquals(1, (known.last() as ChatEvent.Completed).turn.toolCalls.size)
        val (missing, nothing) = run(start, toolStart(0, "toolu_1"), toolArgs(0, """{"q":"a"}"""), stop(0), """{"type":"message_stop"}""")
        assertEquals(null, nothing)
        assertEquals(1, (missing.last() as ChatEvent.Completed).turn.toolCalls.size)
    }

    @Test
    fun `a call left open at the output limit is neither run nor sent back`() = runTest {
        val (emitted, thrown) = run(*(listOf(start) + text(0, "Writing it:") + listOf(toolStart(1, "toolu_1"), toolArgs(1, """{"path":"a.txt","content":"half""")) + end("max_tokens")).toTypedArray())
        assertEquals(null, thrown)
        val turn = (emitted.last() as ChatEvent.Completed).turn
        assertEquals(StopReason.MAX_TOKENS, turn.stopReason)
        assertTrue(turn.toolCalls.isEmpty())
        assertEquals(listOf("text"), LlmJson.parseToJsonElement(turn.rawPayload!!).jsonArray.map { (it.jsonObject["type"] as JsonPrimitive).content })
        assertTrue(turn.callCutOff)
        // A closed call at the output limit is kept as before (the agent doesn't run a cut-off reply's calls either way).
        val (closed, _) = run(*(listOf(start, toolStart(0, "toolu_1"), toolArgs(0, "{}"), stop(0)) + end("max_tokens")).toTypedArray())
        assertEquals(1, (closed.last() as ChatEvent.Completed).turn.toolCalls.size)
        assertFalse((closed.last() as ChatEvent.Completed).turn.callCutOff)
    }

    @Test
    fun `another host's own stop reason for a finished call still runs it`() = runTest {
        val events = listOf(start, toolStart(0, "toolu_1"), toolArgs(0, """{"q":"a"}"""), stop(0)) + end("tool_calls")
        val server = ScriptedServer(listOf(200 to anthropicSse(*events.toTypedArray())))
        val gateway = AnthropicChatModel(server.client, ProviderConfig("g", "Proxy", ApiFormat.ANTHROPIC_MESSAGES, "https://proxy.example", "claude-opus-5-5"), "k")
        assertEquals(1, (gateway.stream(request).toList().last() as ChatEvent.Completed).turn.toolCalls.size)
    }

    @Test
    fun `discarded replies get two retries at most, other failures what the loop says`() {
        val schema = AnthropicFailures.discarded("schema_enforcement_failed", hasCalls = false, model = "m")!!
        val unknown = AnthropicFailures.discarded("new_reason", hasCalls = true, model = "m")!!
        listOf(schema, unknown).forEach { e ->
            assertEquals(2, Failover.retriesFor(e, 3))
            assertEquals(1, Failover.retriesFor(e, 1))
            assertTrue(Failover.switchesAfterRetries(e))
        }
        assertEquals(3, Failover.retriesFor(LlmException("busy", retryable = true), 3))
    }

    @Test
    fun `the data retention 400 says what to do, on any host`() = runTest {
        val body = """{"type":"error","error":{"type":"invalid_request_error","message":"In order to access this model, your organization or workspace must have data retention enabled."}}"""
        listOf("https://api.anthropic.com", "https://gateway.example.com").forEach { host ->
            val server = ScriptedServer(listOf(400 to body))
            val e = assertFailsWith<LlmException> { model(server.client, host).stream(request).toList() }
            assertEquals(LlmErrorText(LlmErrorText.Kind.DATA_RETENTION, listOf("claude-opus-5-5")), e.text)
            assertEquals(
                "claude-opus-5-5 only works with 30-day data retention, and it's off for this API key's organization or workspace. Turn it on in the " +
                    "Claude Console under Data retention, use a key from a workspace that has it, or switch to Claude Opus 5.5, which doesn't need it.",
                e.message,
            )
            assertEquals(false, e.retryable)
            assertEquals(LlmFailure.OTHER, e.kind)
            assertEquals(400, e.httpStatus)
            assertEquals(body, e.rawBody)
            assertEquals(1, server.requests.size)
        }
    }
}
