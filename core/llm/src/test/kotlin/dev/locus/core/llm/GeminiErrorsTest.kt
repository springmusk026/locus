package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Gemini's errors, blocks and odd endings (https://aistudio.google.com/docs/api-errors.md?generate-content=true). */
class GeminiErrorsTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val config = ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-4-neon", effort = "high")
    private val request = ChatRequest("sys", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())

    private class Reply(val status: HttpStatusCode, val body: String, val headers: List<Pair<String, String>> = emptyList())

    /** A model whose server answers each request with the next of [replies]; [sent] collects the request bodies. */
    private fun model(vararg replies: Reply, sent: MutableList<String> = mutableListOf()): GeminiChatModel {
        var i = 0
        val http = HttpClient(MockEngine { req ->
            sent += (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val r = replies[minOf(i++, replies.lastIndex)]
            val headers = headersOf(*(r.headers + (HttpHeaders.ContentType to "application/json")).map { (k, v) -> k to listOf(v) }.toTypedArray())
            respond(ByteReadChannel(r.body), r.status, headers)
        })
        return GeminiChatModel(http, config, "fake-gemini-key")
    }

    private suspend fun failure(vararg replies: Reply): LlmException = assertFailsWith<LlmException> { model(*replies).stream(request).toList() }

    private val rateLimited = """{"error":{"code":429,"message":"Resource has been exhausted (e.g. check quota).","status":"RESOURCE_EXHAUSTED","details":[""" +
        """{"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[{"quotaMetric":"generativelanguage.googleapis.com/generate_content_requests","quotaId":"GenerateRequestsPerMinutePerProjectPerModel"}]},""" +
        """{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"37s"}]}}"""

    @Test
    fun `a 429 is a retryable rate limit that waits as RetryInfo says, unless retry-after says otherwise`() = runTest {
        val e = failure(Reply(HttpStatusCode.TooManyRequests, rateLimited))
        assertEquals(LlmFailure.RATE_LIMIT, e.kind)
        assertTrue(e.retryable)
        assertEquals(37_000, e.retryAfterMs)
        assertEquals("RESOURCE_EXHAUSTED", e.errorCode)
        assertEquals(5_000, failure(Reply(HttpStatusCode.TooManyRequests, rateLimited, listOf("retry-after" to "5"))).retryAfterMs)
        // A per-day quota won't lift by retrying.
        val daily = failure(Reply(HttpStatusCode.TooManyRequests, rateLimited.replace("PerMinute", "PerDay")))
        assertEquals(LlmFailure.QUOTA, daily.kind)
        assertFalse(daily.retryable)
    }

    @Test
    fun `prepaid credit used up is a billing limit, and server faults are transient`() = runTest {
        val credit = failure(Reply(HttpStatusCode.PaymentRequired, """{"error":{"code":402,"message":"Your Prepay credit balance is depleted.","status":"RESOURCE_EXHAUSTED"}}"""))
        assertEquals(LlmFailure.QUOTA, credit.kind)
        assertFalse(credit.retryable)
        val unavailable = failure(Reply(HttpStatusCode.ServiceUnavailable, """{"error":{"code":503,"message":"The model is overloaded.","status":"UNAVAILABLE"}}"""))
        assertEquals(LlmFailure.OVERLOADED, unavailable.kind)
        assertTrue(unavailable.retryable)
        assertTrue(failure(Reply(HttpStatusCode.GatewayTimeout, """{"error":{"code":504,"status":"DEADLINE_EXCEEDED"}}""")).retryable)
    }

    @Test
    fun `a prompt over the window is a context overflow`() = runTest {
        val e = failure(
            Reply(HttpStatusCode.BadRequest, """{"error":{"code":400,"message":"The input token count (1200000) exceeds the maximum number of tokens allowed (1048576).","status":"INVALID_ARGUMENT"}}"""),
        )
        assertEquals(LlmFailure.CONTEXT_OVERFLOW, e.kind)
        assertFalse(e.retryable)
    }

    @Test
    fun `a refused or invalid key is an auth failure`() = runTest {
        val invalid = """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT","details":[""" +
            """{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"API_KEY_INVALID","domain":"googleapis.com"}]}}"""
        val e = failure(Reply(HttpStatusCode.BadRequest, invalid))
        assertEquals(LlmFailure.AUTH, e.kind)
        assertTrue("API key not valid" in e.message.orEmpty())
        assertEquals(LlmFailure.AUTH, failure(Reply(HttpStatusCode.Forbidden, """{"error":{"code":403,"message":"Permission denied.","status":"PERMISSION_DENIED"}}""")).kind)
        assertEquals(LlmFailure.AUTH, failure(Reply(HttpStatusCode.Unauthorized, """{"error":{"code":401,"status":"UNAUTHENTICATED"}}""")).kind)
        // Free tier not in this region: the server's words, not retried.
        val region = failure(Reply(HttpStatusCode.BadRequest, """{"error":{"code":400,"message":"User location is not supported for the API use.","status":"FAILED_PRECONDITION"}}"""))
        assertEquals(LlmFailure.OTHER, region.kind)
        assertTrue("User location is not supported" in region.message.orEmpty())
    }

    @Test
    fun `a safety stop and a blocked prompt end as refusals with the reason`() = runTest {
        val safety = sse(
            null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"I"}]}}]}""",
            null to """{"candidates":[{"finishReason":"SAFETY","finishMessage":"Unsafe content"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1}}""",
        )
        val turn = (model(Reply(HttpStatusCode.OK, safety)).stream(request).toList().last() as ChatEvent.Completed).turn
        assertEquals(StopReason.REFUSAL, turn.stopReason)
        assertEquals("SAFETY: Unsafe content", turn.refusalDetail)

        val blocked = sse(null to """{"promptFeedback":{"blockReason":"PROHIBITED_CONTENT"},"usageMetadata":{"promptTokenCount":10}}""")
        val refusal = (model(Reply(HttpStatusCode.OK, blocked)).stream(request).toList().last() as ChatEvent.Completed).turn
        assertEquals(StopReason.REFUSAL, refusal.stopReason)
        assertEquals("The prompt was blocked (PROHIBITED_CONTENT).", refusal.refusalDetail)
        assertEquals("", refusal.text)
    }

    @Test
    fun `an error in the stream, a malformed call and a stream with no finishReason fail`() = runTest {
        val midStream = sse(
            null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"Hi"}]}}]}""",
            null to """{"error":{"code":503,"message":"The model is overloaded.","status":"UNAVAILABLE"}}""",
        )
        val overloaded = failure(Reply(HttpStatusCode.OK, midStream))
        assertEquals(LlmFailure.OVERLOADED, overloaded.kind)
        assertTrue(overloaded.retryable)

        val malformed = sse(null to """{"candidates":[{"finishReason":"MALFORMED_FUNCTION_CALL"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":3}}""")
        val events = mutableListOf<ChatEvent>()
        val e = assertFailsWith<LlmException> { model(Reply(HttpStatusCode.OK, malformed)).stream(request).collect { events += it } }
        assertEquals(LlmFailure.TRANSIENT, e.kind)
        assertEquals("MALFORMED_FUNCTION_CALL", e.errorCode)
        assertIs<ChatEvent.UsageSoFar>(events.last(), "the attempt's tokens are counted")

        val missing = failure(Reply(HttpStatusCode.OK, sse(null to """{"candidates":[{"finishReason":"MISSING_THOUGHT_SIGNATURE"}]}""")))
        assertFalse(missing.retryable)

        val cut = failure(Reply(HttpStatusCode.OK, sse(null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"Hal"}]}}]}""")))
        assertEquals(LlmFailure.TRANSIENT, cut.kind)
        assertTrue("finishReason" in cut.cause?.message.orEmpty())
    }

    @Test
    fun `a request reports its usage once, also when it ends malformed`() = runTest {
        // Usage on an early chunk and again on the last one: still one request, one first report (AttemptSpend counts
        // each), then its whole bill as one final report, which replaces it there (#858).
        val early = sse(
            null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"Hi"}]}}],"usageMetadata":{"promptTokenCount":10}}""",
            null to """{"candidates":[{"finishReason":"MALFORMED_FUNCTION_CALL"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":3}}""",
        )
        val late = sse(null to """{"candidates":[{"finishReason":"MALFORMED_FUNCTION_CALL"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":3}}""")
        val missing = sse(null to """{"candidates":[{"finishReason":"MISSING_THOUGHT_SIGNATURE"}],"usageMetadata":{"promptTokenCount":10}}""")
        for (body in listOf(early, late, missing)) {
            val events = mutableListOf<ChatEvent>()
            assertFailsWith<LlmException> { model(Reply(HttpStatusCode.OK, body)).stream(request).collect { events += it } }
            assertEquals(1, events.count { it is ChatEvent.UsageSoFar && !it.final }, body)
            assertEquals(1, events.count { it is ChatEvent.UsageSoFar && it.final }, body)
            assertTrue((events.last() as ChatEvent.UsageSoFar).final, body)
        }
    }

    @Test
    fun `a server fault carries no error code, so repeated 500s still read as a request problem`() = runTest {
        val internal = failure(Reply(HttpStatusCode.InternalServerError, """{"error":{"code":500,"message":"An internal error has occurred.","status":"INTERNAL"}}"""))
        assertEquals(LlmFailure.TRANSIENT, internal.kind)
        assertEquals(null, internal.errorCode)
        assertEquals(null, failure(Reply(HttpStatusCode.ServiceUnavailable, """{"error":{"code":503,"status":"UNAVAILABLE"}}""")).errorCode)
        // The same in the stream.
        val midStream = sse(null to """{"error":{"code":500,"message":"Internal error","status":"INTERNAL"}}""")
        assertEquals(null, failure(Reply(HttpStatusCode.OK, midStream)).errorCode)
        // Client errors keep their status.
        assertEquals("PERMISSION_DENIED", failure(Reply(HttpStatusCode.Forbidden, """{"error":{"code":403,"status":"PERMISSION_DENIED"}}""")).errorCode)
    }

    @Test
    fun `a model that only works in thinking mode is asked once more without the level`() = runTest {
        val refused = """{"error":{"code":400,"message":"Budget 0 is invalid. This model only works in thinking mode.","status":"INVALID_ARGUMENT"}}"""
        val ok = sse(null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""")
        val sent = mutableListOf<String>()
        model(Reply(HttpStatusCode.BadRequest, refused), Reply(HttpStatusCode.OK, ok), sent = sent).stream(request).toList()
        assertEquals(2, sent.size)
        assertTrue("thinkingLevel" in sent[0] && "thinkingLevel" !in sent[1])
    }

    @Test
    fun `a model that refuses the thinking level is asked once more without it, and the refusal is remembered`() = runTest {
        val refused = """{"error":{"code":400,"message":"Thinking level xhigh is not supported for this model.","status":"INVALID_ARGUMENT"}}"""
        val ok = sse(null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""")
        val sent = mutableListOf<String>()
        val gemini = model(Reply(HttpStatusCode.BadRequest, refused), Reply(HttpStatusCode.OK, ok), sent = sent)
        assertIs<ChatEvent.Completed>(gemini.stream(request).toList().last())
        assertEquals(2, sent.size)
        assertTrue("thinkingLevel" in sent[0] && "thinkingLevel" !in sent[1] && "includeThoughts" in sent[1])
        // Remembered: the next request leaves it out from the start.
        assertTrue("thinkingLevel" !in gemini.wireBody(request).toString())
    }

    @Test
    fun `an output limit over the model's own is left out once refused`() = runTest {
        val refused = """{"error":{"code":400,"message":"The specified max_output_tokens exceeds the maximum allowed (8192).","status":"INVALID_ARGUMENT"}}"""
        val ok = sse(null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""")
        val sent = mutableListOf<String>()
        model(Reply(HttpStatusCode.BadRequest, refused), Reply(HttpStatusCode.OK, ok), sent = sent).stream(request).toList()
        assertTrue("maxOutputTokens" in sent[0] && "maxOutputTokens" !in sent[1])
        // Any other 400 is not retried.
        val sentOnce = mutableListOf<String>()
        assertFailsWith<LlmException> {
            model(Reply(HttpStatusCode.BadRequest, """{"error":{"code":400,"message":"Invalid JSON payload.","status":"INVALID_ARGUMENT"}}"""), sent = sentOnce).stream(request).toList()
        }
        assertEquals(1, sentOnce.size)
    }
}
