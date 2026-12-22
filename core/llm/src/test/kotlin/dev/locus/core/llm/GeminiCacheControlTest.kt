package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.GEMINI_BASE_URL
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
import kotlinx.serialization.json.JsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One-off Gemini 4 requests send `"cacheControl": {"mode": "OFF"}`, and every Gemini 4 reply carries its estimated
 * cache writes (#784), on the native adapter and Gemini's OpenAI-compatible endpoint. Fixed clocks on both sides of
 * 2027-01-12.
 */
class GeminiCacheControlTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val before = GeminiCacheWrites.BILLED_FROM_MS - 1
    private val after = GeminiCacheWrites.BILLED_FROM_MS
    private val native = ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-neon")
    private val chat = ChatRequest("You are Locus.", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())

    private val usage = """"usageMetadata":{"promptTokenCount":10000,"cachedContentTokenCount":3000,"candidatesTokenCount":5}"""
    private val reply = sse(
        null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]}}],$usage}""",
        null to """{"candidates":[{"content":{"role":"model","parts":[{"text":""}]},"finishReason":"STOP"}],$usage}""",
    )

    private class Reply(val status: HttpStatusCode, val body: String)

    /** [replies] in turn, the last one again; [sent] gets each request body. */
    private fun http(vararg replies: Reply, sent: MutableList<String>): HttpClient {
        var i = 0
        return HttpClient(MockEngine { req ->
            sent += (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val r = replies[minOf(i++, replies.lastIndex)]
            respond(ByteReadChannel(r.body), r.status, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })
    }

    private fun gemini(at: Long, vararg replies: Reply, sent: MutableList<String> = mutableListOf(), config: ProviderConfig = native) =
        GeminiChatModel(http(*replies, sent = sent), config, "fake-gemini-key", cacheWrites = GeminiCacheWrites { at })

    private fun cacheControl(body: String): Any? = (LlmJson.parseToJsonElement(body) as JsonObject)["cacheControl"]

    @Test
    fun `one-off requests to Gemini 4 turn writes off, chats, agent runs and Gemini 3 don't`() {
        val model = gemini(after, Reply(HttpStatusCode.OK, reply))
        assertEquals("""{"mode":"OFF"}""", model.wireBody(chat.copy(cache = false)).toString().let { cacheControl(it).toString() })
        assertEquals("""{"mode":"OFF"}""", cacheControl(model.wireBody(chat.copy(oneOff = true)).toString()).toString())
        assertNull(cacheControl(model.wireBody(chat).toString()), "a chat keeps caching on")
        val three = gemini(after, Reply(HttpStatusCode.OK, reply), config = native.copy(model = "gemini-3.8-flash"))
        assertNull(cacheControl(three.wireBody(chat.copy(cache = false)).toString()))
        // Accepted before the date too, so it is sent already.
        assertEquals("""{"mode":"OFF"}""", cacheControl(gemini(before, Reply(HttpStatusCode.OK, reply)).wireBody(chat.copy(oneOff = true)).toString()).toString())
    }

    @Test
    fun `a proxy speaking Gemini's format gets no cacheControl and no estimate`() = runTest {
        val proxy = native.copy(id = "proxy", baseUrl = "https://gemini.example.com/v1beta")
        val model = gemini(after, Reply(HttpStatusCode.OK, reply), config = proxy)
        assertNull(cacheControl(model.wireBody(chat.copy(oneOff = true)).toString()))
        assertEquals(0, model.stream(chat).toList().filterIsInstance<ChatEvent.Completed>().single().turn.usage!!.cacheWrite)
        assertFalse(GeminiCacheWrites.estimated(ApiFormat.GEMINI, proxy.model, proxy.baseUrl))
    }

    @Test
    fun `a chat reply carries the estimated writes in both the first report and the turn, from the date on`() = runTest {
        val events = gemini(after, Reply(HttpStatusCode.OK, reply)).stream(chat).toList()
        val first = events.filterIsInstance<ChatEvent.UsageSoFar>().single().usage
        val turn = events.filterIsInstance<ChatEvent.Completed>().single().turn.usage!!
        assertEquals(10_000 - 3_000 - 2_050, first.cacheWrite)
        assertEquals(first, turn)
        val earlier = gemini(before, Reply(HttpStatusCode.OK, reply)).stream(chat).toList()
        assertEquals(0, earlier.filterIsInstance<ChatEvent.Completed>().single().turn.usage!!.cacheWrite)
        assertEquals(0, earlier.filterIsInstance<ChatEvent.UsageSoFar>().single().usage.cacheWrite)
    }

    @Test
    fun `a one-off whose writes were turned off writes nothing`() = runTest {
        val events = gemini(after, Reply(HttpStatusCode.OK, reply)).stream(chat.copy(oneOff = true)).toList()
        assertEquals(0, events.filterIsInstance<ChatEvent.Completed>().single().turn.usage!!.cacheWrite)
        assertEquals(0, events.filterIsInstance<ChatEvent.UsageSoFar>().single().usage.cacheWrite)
    }

    @Test
    fun `a 400 naming cacheControl gets the request once more without it, remembered, and then the writes count`() = runTest {
        val refused = """{"error":{"code":400,"message":"Invalid JSON payload received. Unknown name \"cacheControl\": Cannot find field.","status":"INVALID_ARGUMENT"}}"""
        val sent = mutableListOf<String>()
        val model = gemini(after, Reply(HttpStatusCode.BadRequest, refused), Reply(HttpStatusCode.OK, reply), sent = sent)
        val events = model.stream(chat.copy(cache = false)).toList()
        assertEquals(2, sent.size)
        assertTrue("cacheControl" in sent[0])
        assertFalse("cacheControl" in sent[1])
        assertEquals(4_950, events.filterIsInstance<ChatEvent.Completed>().single().turn.usage!!.cacheWrite)
        assertNull(cacheControl(model.wireBody(chat.copy(cache = false)).toString()), "remembered for the next request")
        // Another 400 isn't taken for it.
        RejectedFields.clear()
        val other = mutableListOf<String>()
        val generic = """{"error":{"code":400,"message":"Invalid JSON payload.","status":"INVALID_ARGUMENT"}}"""
        runCatching { gemini(after, Reply(HttpStatusCode.BadRequest, generic), sent = other).stream(chat.copy(cache = false)).toList() }
        assertEquals(1, other.size)
    }

    private val compatReply = sse(
        null to """{"choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""",
        null to """{"choices":[],"usage":{"prompt_tokens":10000,"completion_tokens":5,"total_tokens":10005}}""",
        null to "[DONE]",
    )

    private fun compatible(at: Long, baseUrl: String, model: String, body: String = compatReply, sent: MutableList<String> = mutableListOf()) =
        OpenAiChatModel(http(Reply(HttpStatusCode.OK, body), sent = sent), ProviderConfig("o", "Gemini", ApiFormat.OPENAI_CHAT, baseUrl, model), "k", cacheWrites = GeminiCacheWrites { at })

    @Test
    fun `Gemini's compatible endpoint counts the estimate, one-offs included, and sends no cacheControl`() = runTest {
        val sent = mutableListOf<String>()
        val compat = "https://generativelanguage.googleapis.com/v1beta/openai"
        val turn = compatible(after, compat, "gemini-4-neon", sent = sent).stream(chat.copy(cache = false)).toList()
            .filterIsInstance<ChatEvent.Completed>().single().turn
        assertEquals(10_000 - 2_050, turn.usage!!.cacheWrite)
        assertFalse("cacheControl" in sent.single())
        val earlier = compatible(before, compat, "gemini-4-neon").stream(chat).toList().filterIsInstance<ChatEvent.Completed>().single().turn
        assertEquals(0, earlier.usage!!.cacheWrite)
    }

    @Test
    fun `on the compatible endpoint a reported write count wins, and OpenRouter is left as it reports`() = runTest {
        val compat = "https://generativelanguage.googleapis.com/v1beta/openai"
        val reported = compatReply.replace(""""total_tokens":10005""", """"total_tokens":10005,"prompt_tokens_details":{"cached_tokens":0,"cache_write_tokens":123}""")
        val own = compatible(after, compat, "gemini-4-neon", reported).stream(chat).toList().filterIsInstance<ChatEvent.Completed>().single().turn
        assertEquals(123, own.usage!!.cacheWrite)
        val router = compatible(after, "https://openrouter.ai/api/v1", "google/gemini-4-neon").stream(chat).toList().filterIsInstance<ChatEvent.Completed>().single().turn
        assertEquals(0, router.usage!!.cacheWrite)
    }

    @Test
    fun `the one-off mark changes nothing the Anthropic and OpenAI adapters send`() {
        val engine = RecordingEngine(body = "")
        val anthropic = AnthropicChatModel(engine.client, ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-haiku-5-5"), "k")
        val openai = OpenAiChatModel(engine.client, ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "gpt-5.6"), "k")
        val router = OpenAiChatModel(engine.client, ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "anthropic/claude-haiku-5-5"), "k")
        val responses = OpenAiResponsesModel(engine.client, ProviderConfig("p", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.6"), "k")
        listOf(anthropic, openai, router, responses).forEach { m ->
            assertEquals(m.wireBody(chat), m.wireBody(chat.copy(oneOff = true)), m.format.name)
        }
    }
}
