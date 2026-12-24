package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A request that fails after its usage was reported emits that usage once as a final [ChatEvent.UsageSoFar] before
 * the failure (#858, [reportingBill]), on each adapter, from hand-written streams through the real adapter.
 */
class UsageOnFailureTest {
    private val request = ChatRequest("sys", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())

    /** A body that sends [text] and then fails as a dropped connection does. */
    @OptIn(io.ktor.utils.io.InternalAPI::class)
    private class Dropping(text: String, private val failure: IOException = IOException("connection reset")) : ByteReadChannel {
        private val buffer = kotlinx.io.Buffer().apply { write(text.encodeToByteArray()) }
        override val closedCause: Throwable? get() = null
        override val isClosedForRead: Boolean get() = false
        override val readBuffer: kotlinx.io.Source get() = buffer
        override suspend fun awaitContent(min: Int): Boolean {
            if (buffer.size >= min) return true
            // The client copies the body on: a moment for the reader to take what was copied before the copy fails.
            kotlinx.coroutines.delay(DROP_DELAY_MS)
            throw failure
        }
        override fun cancel(cause: Throwable?) = Unit

        private companion object {
            const val DROP_DELAY_MS = 200L
        }
    }

    /** A client answering every POST with [body], or with [dropAfter] and then a dropped connection. */
    private fun client(body: String, dropAfter: Boolean = false) = HttpClient(
        MockEngine { req ->
            if (req.method != HttpMethod.Post) return@MockEngine respond("", HttpStatusCode.NotFound)
            respond(if (dropAfter) Dropping(body) else ByteReadChannel(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        },
    )

    /** What [flow] emitted, and what it threw. */
    private suspend fun run(flow: Flow<ChatEvent>): Pair<List<ChatEvent>, Throwable?> {
        var thrown: Throwable? = null
        val events = flow.catch { thrown = it }.toList()
        return events to thrown
    }

    private fun List<ChatEvent>.finals() = filterIsInstance<ChatEvent.UsageSoFar>().filter { it.final }

    /** Exactly one final report, the last event, with [usage]. */
    private fun assertOneFinal(usage: TokenUsage, events: List<ChatEvent>, thrown: Throwable?, what: String) {
        assertTrue(thrown != null, "$what fails")
        assertTrue(events.none { it is ChatEvent.Completed }, what)
        assertEquals(1, events.finals().size, what)
        assertSame(events.finals().single(), events.last(), "$what: the bill comes just before the failure")
        assertEquals(usage, events.finals().single().usage, what)
    }

    // ---- Anthropic --------------------------------------------------------------------------------------------------

    private fun anthropic(client: HttpClient) =
        AnthropicChatModel(client, ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"), "k")

    private val start = """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[],"usage":{"input_tokens":1200,"output_tokens":1}}}"""
    private val text = listOf(
        """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Partial"}}""",
        """{"type":"content_block_stop","index":0}""",
    )
    private fun delta(reason: String) = """{"type":"message_delta","delta":{"stop_reason":"$reason"},"usage":{"output_tokens":300}}"""
    private val overloaded = """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""

    @Test
    fun `anthropic reports the whole bill of a reply that filled the window`() = runTest {
        val body = anthropicSse(*(listOf(start) + text + delta(AnthropicChatModel.CONTEXT_WINDOW_EXCEEDED) + """{"type":"message_stop"}""").toTypedArray())
        val (events, thrown) = run(anthropic(client(body)).stream(request))
        assertEquals(LlmFailure.CONTEXT_OVERFLOW, (thrown as LlmException).kind)
        assertOneFinal(TokenUsage(1200, 300), events, thrown, "model_context_window_exceeded")
    }

    @Test
    fun `anthropic reports the whole bill when an error or a dropped connection follows message_delta`() = runTest {
        val errorAfter = anthropicSse(*(listOf(start) + text + delta("end_turn") + overloaded).toTypedArray())
        val (events, thrown) = run(anthropic(client(errorAfter)).stream(request))
        assertEquals(LlmFailure.OVERLOADED, (thrown as LlmException).kind)
        assertOneFinal(TokenUsage(1200, 300), events, thrown, "an error event after message_delta")

        val dropped = anthropicSse(*(listOf(start) + text + delta("end_turn")).toTypedArray())
        val (lost, cause) = run(anthropic(client(dropped, dropAfter = true)).stream(request))
        assertIs<IOException>(cause)
        assertOneFinal(TokenUsage(1200, 300), lost, cause, "a connection lost after message_delta")
    }

    @Test
    fun `anthropic keeps only message_start's report when it breaks before message_delta`() = runTest {
        val body = anthropicSse(*(listOf(start) + text + overloaded).toTypedArray())
        val (events, thrown) = run(anthropic(client(body)).stream(request))
        assertIs<LlmException>(thrown)
        assertTrue(events.finals().isEmpty())
        assertEquals(TokenUsage(1200, 1), events.filterIsInstance<ChatEvent.UsageSoFar>().single().usage)
    }

    @Test
    fun `anthropic reports nothing more for a completed reply`() = runTest {
        val body = anthropicSse(*(listOf(start) + text + delta("end_turn") + """{"type":"message_stop"}""").toTypedArray())
        val (events, thrown) = run(anthropic(client(body)).stream(request))
        assertNull(thrown)
        assertTrue(events.finals().isEmpty())
        assertEquals(TokenUsage(1200, 300), (events.last() as ChatEvent.Completed).turn.usage)
    }

    // ---- Responses --------------------------------------------------------------------------------------------------

    private fun responses(client: HttpClient) =
        OpenAiResponsesModel(client, ProviderConfig("p", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6-astra", effort = "high"), "sk")

    private val created = """{"type":"response.created","response":{"id":"resp_1","status":"in_progress","output":[],"usage":null}}"""
    private val usage = """{"input_tokens":5000,"output_tokens":4000,"output_tokens_details":{"reasoning_tokens":4000},"input_tokens_details":{"cached_tokens":1000}}"""
    private val billed = TokenUsage(5000, 4000, cacheRead = 1000, reasoning = 4000)
    private fun incomplete(usage: String) =
        """{"type":"response.incomplete","response":{"id":"resp_1","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[],"usage":$usage}}"""

    @Test
    fun `responses reports an incomplete reply without text, with its usage or as billed without figures`() = runTest {
        val (events, thrown) = run(responses(client(sse(null to created, null to incomplete(usage)))).stream(request))
        assertEquals("incomplete:max_output_tokens", (thrown as LlmException).errorCode)
        assertOneFinal(billed, events, thrown, "incomplete with usage")

        // The API reference's example shows `usage: null`: billed, no figures, for AttemptSpend to estimate.
        val (none, cause) = run(responses(client(sse(null to created, null to incomplete("null")))).stream(request))
        assertOneFinal(TokenUsage(0, 0), none, cause, "incomplete without usage")
    }

    @Test
    fun `responses reports a failed response's usage, and nothing when it has none`() = runTest {
        val failed = """{"type":"response.failed","response":{"id":"resp_1","status":"failed","error":{"code":"server_error","message":"boom"},"usage":$usage}}"""
        val (events, thrown) = run(responses(client(sse(null to created, null to failed))).stream(request))
        assertOneFinal(billed, events, thrown, "response.failed with usage")

        val bare = """{"type":"response.failed","response":{"id":"resp_1","status":"failed","error":{"code":"server_error","message":"boom"},"usage":null}}"""
        val (none, cause) = run(responses(client(sse(null to created, null to bare))).stream(request))
        assertIs<LlmException>(cause)
        assertTrue(none.none { it is ChatEvent.UsageSoFar }, "nothing says it was billed")

        val error = """{"type":"error","code":"server_error","message":"boom"}"""
        val (plain, failure) = run(responses(client(sse(null to created, null to error))).stream(request))
        assertIs<LlmException>(failure)
        assertTrue(plain.none { it is ChatEvent.UsageSoFar })
    }

    @Test
    fun `responses reports the terminal usage when the connection drops after it, and nothing for a completed reply`() = runTest {
        val message = """{"type":"output_text","text":"Hi"}"""
        val completed = """{"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[{"type":"message","role":"assistant","content":[$message]}],"usage":$usage}}"""
        val (events, thrown) = run(responses(client(sse(null to created, null to completed), dropAfter = true)).stream(request))
        assertIs<IOException>(thrown)
        assertOneFinal(billed, events, thrown, "dropped after response.completed")

        val (done, none) = run(responses(client(sse(null to created, null to completed))).stream(request))
        assertNull(none)
        assertTrue(done.none { it is ChatEvent.UsageSoFar })
        assertEquals(billed, (done.last() as ChatEvent.Completed).turn.usage)
    }

    // ---- Gemini -----------------------------------------------------------------------------------------------------

    private fun gemini(client: HttpClient) =
        GeminiChatModel(client, ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, "https://proxy.example/v1beta", "gemini-3-pro", effort = "high"), "key")

    private val first = """{"candidates":[{"content":{"role":"model","parts":[{"text":"Hi"}]}}],"usageMetadata":{"promptTokenCount":900}}"""
    private val last = """{"candidates":[{"content":{"role":"model","parts":[{"text":" there"}]}}],"usageMetadata":{"promptTokenCount":900,"candidatesTokenCount":20,"thoughtsTokenCount":300}}"""
    private val total = TokenUsage(900, 320, reasoning = 300)

    @Test
    fun `gemini reports the last count, thinking included, for a finish that isn't a reply`() = runTest {
        for (reason in listOf("MALFORMED_FUNCTION_CALL", "MISSING_THOUGHT_SIGNATURE")) {
            val end = """{"candidates":[{"finishReason":"$reason"}],"usageMetadata":{"promptTokenCount":900,"candidatesTokenCount":20,"thoughtsTokenCount":300}}"""
            val (events, thrown) = run(gemini(client(sse(null to first, null to end))).stream(request))
            assertEquals(reason, (thrown as LlmException).errorCode)
            assertOneFinal(total, events, thrown, reason)
            assertTrue(!events.finals().single().partial, "the reply ended: the count is its whole bill")
            // The first report stays: the final one replaces it (AttemptSpend).
            assertEquals(TokenUsage(900, 0), events.filterIsInstance<ChatEvent.UsageSoFar>().first { !it.final }.usage)
        }
    }

    @Test
    fun `gemini reports the last count for a mid-stream error, a cut-off and a dropped connection`() = runTest {
        val error = """{"error":{"code":500,"message":"Internal error","status":"INTERNAL"}}"""
        val (events, thrown) = run(gemini(client(sse(null to first, null to last, null to error))).stream(request))
        assertOneFinal(total, events, thrown, "an error object")

        val (cut, cause) = run(gemini(client(sse(null to first, null to last))).stream(request))
        assertTrue("finishReason" in cause?.cause?.message.orEmpty())
        assertOneFinal(total, cut, cause, "a cut-off")

        val (dropped, lost) = run(gemini(client(sse(null to first, null to last), dropAfter = true)).stream(request))
        assertIs<IOException>(lost)
        assertOneFinal(total, dropped, lost, "a dropped connection")
        // Broken before its end, the last count may miss what streamed after it.
        for (e in listOf(events, cut, dropped)) assertTrue(e.finals().single().partial)

        // Only the first, prompt-only count came: partial, so what streamed is still counted (AttemptSpend).
        val (early, broke) = run(gemini(client(sse(null to first), dropAfter = true)).stream(request))
        assertOneFinal(TokenUsage(900, 0), early, broke, "a drop after the first count")
        assertTrue(early.finals().single().partial)
    }

    @Test
    fun `a failure in the collector isn't followed by a report`() = runTest {
        val ours = IllegalStateException("the collector broke")
        val seen = mutableListOf<ChatEvent>()
        val thrown = assertFailsWith<IllegalStateException> {
            gemini(client(sse(null to first, null to last))).stream(request).collect { event ->
                seen += event
                if (event is ChatEvent.TextDelta && event.text == " there") throw ours
            }
        }
        // The same exception, and nothing emitted after it (that would break Flow's exception transparency).
        assertSame(ours, thrown)
        assertIs<ChatEvent.TextDelta>(seen.last())
        assertTrue(seen.finals().isEmpty())
    }

    // ---- Chat Completions -------------------------------------------------------------------------------------------

    private fun chat(client: HttpClient) =
        OpenAiChatModel(client, ProviderConfig("p", "Ollama", ApiFormat.OPENAI_CHAT, "http://10.0.0.2:11434/v1", "qwen3", requiresKey = false), null)

    private val textChunk = """{"choices":[{"index":0,"delta":{"content":"Hi"}}]}"""
    private val usageChunk = """{"choices":[],"usage":{"prompt_tokens":700,"completion_tokens":40}}"""

    @Test
    fun `chat completions reports the last usage chunk for an error after or with it, and a cut-off after it`() = runTest {
        val error = """{"error":{"message":"upstream failed","code":502}}"""
        val (events, thrown) = run(chat(client(sse(null to textChunk, null to usageChunk, null to error))).stream(request))
        assertOneFinal(TokenUsage(700, 40), events, thrown, "an error chunk after usage")

        val with = """{"choices":[],"usage":{"prompt_tokens":700,"completion_tokens":40},"error":{"message":"upstream failed","code":502}}"""
        val (together, cause) = run(chat(client(sse(null to textChunk, null to with))).stream(request))
        assertOneFinal(TokenUsage(700, 40), together, cause, "an error chunk with usage")

        val (cut, why) = run(chat(client(sse(null to textChunk, null to usageChunk))).stream(request))
        assertTrue("[DONE]" in why?.cause?.message.orEmpty())
        assertOneFinal(TokenUsage(700, 40), cut, why, "a cut-off after usage")

        val (none, failure) = run(chat(client(sse(null to textChunk, null to error))).stream(request))
        assertIs<LlmException>(failure)
        assertTrue(none.none { it is ChatEvent.UsageSoFar }, "no usage chunk, nothing reported")

        // Running counts on every chunk: partial until the reply says why it finished.
        val running = """{"choices":[{"index":0,"delta":{"content":"Hi"}}],"usage":{"prompt_tokens":700,"completion_tokens":1}}"""
        val finish = """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":700,"completion_tokens":40}}"""
        assertTrue(run(chat(client(sse(null to running, null to error))).stream(request)).first.finals().single().partial)
        assertTrue(!run(chat(client(sse(null to finish, null to error))).stream(request)).first.finals().single().partial)
    }

    @Test
    fun `chat completions reports a size limit after usage, and nothing for a completed reply`() = runTest {
        // One line over the 8 MB a line may have: a broken server, failed with the size limit's LlmException.
        val huge = "data: " + "x".repeat(StreamLimits.Default.lineBytes + 1) + "\n\n"
        val (events, thrown) = run(chat(client(sse(null to textChunk, null to usageChunk) + huge)).stream(request))
        assertTrue("MB" in thrown?.message.orEmpty())
        assertOneFinal(TokenUsage(700, 40), events, thrown, "the size limit")

        val done = """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
        val (ok, none) = run(chat(client(sse(null to textChunk, null to done, null to usageChunk, null to "[DONE]"))).stream(request))
        assertNull(none)
        assertTrue(ok.none { it is ChatEvent.UsageSoFar })
    }

    // ---- Key pool ---------------------------------------------------------------------------------------------------

    @Test
    fun `a key that failed after its bill passes the bill on, and the next key answers`() = runTest {
        val limited = """{"type":"response.failed","response":{"id":"resp_1","status":"failed","error":{"code":"rate_limit_exceeded","message":"Rate limit reached"},"usage":$usage}}"""
        val message = """{"type":"output_text","text":"Hi"}"""
        val completed = """{"type":"response.completed","response":{"id":"resp_2","status":"completed","output":[{"type":"message","role":"assistant","content":[$message]}],"usage":{"input_tokens":10,"output_tokens":2}}}"""
        val server = ScriptedServer(listOf(200 to sse(null to created, null to limited), 200 to sse(null to created, null to completed)))
        val config = ProviderConfig("p", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6-astra", effort = "high")
        val pool = KeyPoolChatModel(ApiFormat.OPENAI_RESPONSES, "p", listOf("k1", "k2"), KeyPool()) { key -> OpenAiResponsesModel(server.client, config, key) }
        val events = pool.stream(request).toList()
        assertEquals(2, server.requests.size, "the second key took over")
        assertEquals(billed, events.finals().single().usage)
        assertEquals(TokenUsage(10, 2), (events.last() as ChatEvent.Completed).turn.usage)
    }
}
