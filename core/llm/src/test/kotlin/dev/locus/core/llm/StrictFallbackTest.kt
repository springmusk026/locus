package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A provider that refuses a strict schema (docs/design/mcp-connectors.md, "Strict tool mode"): the request goes
 * once more without strict, the reply streams as usual, and [ChatEvent.StrictOff] tells the agent loop to keep
 * strict off for the rest of the chat. Anything else about the 400 is the user's error as before.
 */
class StrictFallbackTest {
    /** Refusals are remembered per provider until restart (RejectedFields): each test starts from none. */
    @kotlin.test.BeforeTest
    @kotlin.test.AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    /** 400 with [refusal] to the first request, then [ok]; records each request. */
    private class Server(private val ok: String, private val refusal: String?, private val refuseAll: Boolean = false) {
        val requests = mutableListOf<HttpRequestData>()
        val client = HttpClient(
            MockEngine { request ->
                if (request.method != HttpMethod.Post) return@MockEngine respond("", HttpStatusCode.NotFound)
                requests += request
                if (refusal != null && (refuseAll || requests.size == 1)) {
                    respond(ByteReadChannel(refusal), HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond(ByteReadChannel(ok), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
            },
        )

        fun body(i: Int): String = (requests[i].body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
    }

    private fun json(text: String): JsonObject = LlmJson.parseToJsonElement(text).jsonObject

    private val typed = ToolSpec(
        "find", "Finds", json("""{"type":"object","properties":{"q":{"type":"string"},"n":{"type":"integer"}},"required":["q","n"]}"""), strict = true,
    )
    private val request = ChatRequest("sys", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), listOf(typed), "key")

    private val anthropicOk = sse(
        "message_start" to """{"type":"message_start","message":{"id":"m","role":"assistant","content":[]}}""",
        "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}""",
        "content_block_stop" to """{"type":"content_block_stop","index":0}""",
        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
        "message_stop" to """{"type":"message_stop"}""",
    )

    // The live refusal measured on 2026-12-16 (an object schema without additionalProperties: false).
    private val anthropicRefusal =
        """{"type":"error","error":{"type":"invalid_request_error","message":"tools.0.custom.input_schema: For 'object' type, 'additionalProperties' must be explicitly set to false"}}"""

    private fun anthropic(server: Server) =
        AnthropicChatModel(server.client, ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-haiku-5-5"), "k")

    @Test
    fun `Anthropic resends once without strict and says so`() = runTest {
        val server = Server(anthropicOk, anthropicRefusal)
        val events = anthropic(server).stream(request).toList()
        assertEquals(2, server.requests.size)
        assertTrue("\"strict\":true" in server.body(0))
        assertFalse("\"strict\"" in server.body(1), server.body(1))
        assertEquals(ChatEvent.StrictOff, events.first())
        assertEquals("Hi", (events.last() as ChatEvent.Completed).turn.text)
    }

    @Test
    fun `too complex for compilation and unsupported keywords count as refusals`() = runTest {
        listOf(
            """{"type":"error","error":{"type":"invalid_request_error","message":"Schema is too complex for compilation."}}""",
            """{"type":"error","error":{"type":"invalid_request_error","message":"tools.0.custom.input_schema: 'minimum' is not supported"}}""",
        ).forEach { refusal ->
            val server = Server(anthropicOk, refusal)
            assertEquals(ChatEvent.StrictOff, anthropic(server).stream(request).toList().first())
        }
    }

    @Test
    fun `another 400, or one with nothing strict sent, is the error it always was`() = runTest {
        val other = """{"type":"error","error":{"type":"invalid_request_error","message":"messages: roles must alternate"}}"""
        val server = Server(anthropicOk, other)
        assertFailsWith<LlmException> { anthropic(server).stream(request).toList() }
        assertEquals(1, server.requests.size)
        // An older chat sends no strict: nothing to drop, no second request.
        val old = Server(anthropicOk, anthropicRefusal)
        assertFailsWith<LlmException> { anthropic(old).stream(request.copy(tools = listOf(typed.copy(strict = false)))).toList() }
        assertEquals(1, old.requests.size)
        // Refused again without strict: one retry only, then the error.
        val twice = Server(anthropicOk, anthropicRefusal, refuseAll = true)
        assertFailsWith<LlmException> { anthropic(twice).stream(request).toList() }
        assertEquals(2, twice.requests.size)
    }

    @Test
    fun `OpenAI Chat and Responses fall back the same way`() = runTest {
        val refusal = """{"error":{"message":"Invalid schema for function 'find': In context=(), 'additionalProperties' is required to be supplied and to be false.","type":"invalid_request_error","param":"tools[0].function.parameters","code":"invalid_function_parameters"}}"""
        val chatOk = sse(null to """{"choices":[{"delta":{"content":"Hi"}}]}""", null to """{"choices":[{"delta":{},"finish_reason":"stop"}]}""", null to "[DONE]")
        val chat = Server(chatOk, refusal)
        val chatEvents = OpenAiChatModel(chat.client, ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "gpt-5.5"), "k")
            .stream(request).toList()
        assertEquals(ChatEvent.StrictOff, chatEvents.first())
        assertTrue("\"strict\":true" in chat.body(0))
        assertFalse("\"strict\":true" in chat.body(1))

        val responsesOk = sse(null to """{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Hi"}]}]}}""")
        val responses = Server(responsesOk, refusal)
        val responseEvents = OpenAiResponsesModel(responses.client, ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.5"), "k")
            .stream(request).toList()
        assertEquals(ChatEvent.StrictOff, responseEvents.first())
        assertTrue("\"strict\":true" in responses.body(0))
        assertFalse("\"strict\":true" in responses.body(1))
    }
}
