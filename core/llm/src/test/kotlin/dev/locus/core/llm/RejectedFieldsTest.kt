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
import kotlin.test.assertTrue

/** Which errors count as a refused optional field, and how long a refusal is remembered (RejectedFields, FieldRefusal). */
class RejectedFieldsTest {
    private var now = 1_000_000L
    private val realClock = RejectedFields.clock

    @BeforeTest
    fun start() {
        RejectedFields.clear()
        RejectedFields.clock = { now }
    }

    @AfterTest
    fun end() {
        RejectedFields.clear()
        RejectedFields.clock = realClock
    }

    private val config = ProviderConfig("p", "P", ApiFormat.OPENAI_CHAT, "http://192.168.1.5:8080/v1", "local")
    private val request = ChatRequest("s", listOf(Message("u1", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())

    /** A server that answers every request with [status] and [error], and otherwise streams "ok" once [error] is null. */
    private fun server(bodies: MutableList<String>, status: HttpStatusCode, error: (String) -> String?) = HttpClient(
        MockEngine { req ->
            val sent = (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            bodies += sent
            val refusal = error(sent)
            if (refusal != null) {
                respond(ByteReadChannel(refusal), status, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond(ByteReadChannel(sse(null to """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""", null to "[DONE]")), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        },
    )

    @Test
    fun `an error that names the field as refused counts`() {
        val usage = listOf("stream_options", "include_usage")
        assertTrue(FieldRefusal.names("""{"error":{"message":"Unknown parameter: 'stream_options'."}}""", usage))
        assertTrue(FieldRefusal.names("""{"error":{"message":"Unrecognized request argument supplied: stream_options"}}""", usage))
        assertTrue(FieldRefusal.names("""{"error":{"code":"unsupported_parameter","param":"prompt_cache_key","message":"Unsupported parameter."}}""", listOf("prompt_cache_key")))
        assertTrue(FieldRefusal.names("""{"detail":[{"type":"extra_forbidden","loc":["body","session_id"],"msg":"Extra inputs are not permitted","input":"chat-1"}]}""", listOf("session_id")))
        assertTrue(FieldRefusal.names("""[{"error":{"message":"Invalid JSON payload received. Unknown name \"cache_control\" at 'messages[0]': Cannot find field."}}]""", listOf("cache_control")))
        assertTrue(FieldRefusal.names("cache_control is not supported by this model", listOf("cache_control")))
    }

    @Test
    fun `an empty, generic or merely mentioning error never counts`() {
        val cache = listOf("cache_control", "session_id", "prompt_cache_key")
        assertFalse(FieldRefusal.names("", cache))
        assertFalse(FieldRefusal.names("""{"error":{"message":""}}""", cache))
        assertFalse(FieldRefusal.names("""{"error":{"message":"Invalid input","type":"invalid_request_error"}}""", cache))
        // The field is named, but the error is about something else.
        assertFalse(FieldRefusal.names("""{"error":{"message":"Too many requests for session_id chat-1. Try again later."}}""", cache))
        assertFalse(FieldRefusal.names("""{"error":{"message":"cache_control: Invalid value 'persistent', expected 'ephemeral'"}}""", cache))
        // FastAPI echoes the whole request back in `input`: that the request carried the field says nothing.
        assertFalse(FieldRefusal.names(ECHOED_422, cache + "stream_options"))
    }

    @Test
    fun `a validation error that echoes the request doesn't drop or remember stream_options`() = runTest {
        val bodies = mutableListOf<String>()
        val client = server(bodies, HttpStatusCode.UnprocessableEntity) { ECHOED_422 }
        assertFailsWith<LlmException> { OpenAiChatModel(client, config, "k").stream(request).toList() }
        // No retry without it: the error is about a message, not the field.
        assertEquals(1, bodies.size)
        assertFalse(RejectedFields.refused(config, RejectedFields.Field.USAGE))
        assertFailsWith<LlmException> { OpenAiChatModel(client, config, "k").stream(request).toList() }
        assertTrue("stream_options" in bodies.last())
    }

    @Test
    fun `an empty 400 drops nothing`() = runTest {
        val bodies = mutableListOf<String>()
        val client = server(bodies, HttpStatusCode.BadRequest) { "" }
        assertFailsWith<LlmException> { OpenAiChatModel(client, config, "k").stream(request).toList() }
        assertEquals(1, bodies.size)
        assertFalse(RejectedFields.refused(config, RejectedFields.Field.USAGE))
    }

    @Test
    fun `a refusal is forgotten after half an hour`() {
        RejectedFields.reject(config, RejectedFields.Field.CACHE)
        now += RejectedFields.TTL_MS - 1
        assertTrue(RejectedFields.refused(config, RejectedFields.Field.CACHE))
        now += 1
        assertFalse(RejectedFields.refused(config, RejectedFields.Field.CACHE))
        // Once forgotten, it stays forgotten until refused again.
        now -= 1
        assertFalse(RejectedFields.refused(config, RejectedFields.Field.CACHE))
    }

    @Test
    fun `after the memory ends the field is sent again, and a renewed refusal is remembered from then`() = runTest {
        val bodies = mutableListOf<String>()
        val client = server(bodies, HttpStatusCode.BadRequest) { sent ->
            """{"error":{"message":"Unknown parameter: 'stream_options'."}}""".takeIf { "stream_options" in sent }
        }
        OpenAiChatModel(client, config, "k").stream(request).toList()
        assertEquals(2, bodies.size)
        now += RejectedFields.TTL_MS / 2
        OpenAiChatModel(client, config, "k").stream(request).toList()
        assertEquals(3, bodies.size)
        assertFalse("stream_options" in bodies.last())
        now += RejectedFields.TTL_MS / 2
        OpenAiChatModel(client, config, "k").stream(request).toList()
        assertEquals(5, bodies.size)
        assertTrue("stream_options" in bodies[3])
        assertTrue(RejectedFields.refused(config, RejectedFields.Field.USAGE))
    }

    @Test
    fun `an effort value a pydantic server refuses counts as refusing that level`() {
        // vLLM: the printed ValidationError in `message`, and FastAPI's own `detail` list.
        assertTrue(refusesReasoningField(VLLM_LITERAL))
        assertTrue(refusesReasoningField("""{"detail":[{"type":"literal_error","loc":["body","reasoning","effort"],"msg":"Input should be 'low', 'medium' or 'high'","input":"xhigh"}]}"""))
        assertTrue(refusesReasoningField("""{"error":{"message":"reasoning_effort must be one of low, medium, high"}}"""))
        assertTrue(refusesReasoningField("""{"error":{"message":"Invalid value for reasoning_effort: 'xhigh'"}}"""))
        // The field only in the echoed request: an error about something else.
        assertFalse(refusesReasoningField("""{"detail":[{"type":"missing","loc":["body","messages",0,"content"],"msg":"Field required","input":{"reasoning_effort":"xhigh"}}]}"""))
    }

    @Test
    fun `a Responses request whose effort level vLLM refuses goes once more without it, and that level is remembered`() = runTest {
        val bodies = mutableListOf<String>()
        val client = HttpClient(
            MockEngine { req ->
                bodies += (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                if ("\"xhigh\"" in bodies.last()) {
                    respond(ByteReadChannel(VLLM_LITERAL), HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond(ByteReadChannel(sse(null to """{"type":"response.completed","response":{"status":"completed","output":[]}}""")), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
            },
        )
        val vllm = ProviderConfig("v", "vLLM", ApiFormat.OPENAI_RESPONSES, "http://192.168.1.5:8000/v1", "qwen", effort = "xhigh")
        OpenAiResponsesModel(client, vllm, "k").stream(request).toList()
        assertEquals(2, bodies.size)
        assertTrue(RejectedFields.refused(vllm, RejectedFields.Field.REASONING, "xhigh"))
        OpenAiResponsesModel(client, vllm, "k").stream(request).toList()
        assertEquals(3, bodies.size)
    }

    @Test
    fun `a printed pydantic error names the field on one line and refuses it on the next`() {
        val printed = """{"object":"error","message":"1 validation error for ChatCompletionRequest\nstream_options\n  Extra inputs are not permitted [type=extra_forbidden, input_value={'include_usage': True}, input_type=dict]\n    For further information visit https://errors.pydantic.dev/2.9/v/extra_forbidden","type":"BadRequestError","param":null,"code":400}"""
        assertTrue(FieldRefusal.names(printed, listOf("stream_options", "include_usage")))
        // By the field's line alone: its value (`include_usage`) isn't what names it.
        assertTrue(FieldRefusal.names(printed, listOf("stream_options")))
        // Another field's error: the request echoed in input_value doesn't count, whatever it says.
        val echoed = """{"object":"error","message":"1 validation error for ChatCompletionRequest\nmessages.0.content\n  Field required [type=missing, input_value={'role': 'system', 'cache_control': {'type': 'unknown'}}, input_type=dict]","type":"BadRequestError","param":null,"code":400}"""
        assertFalse(FieldRefusal.names(echoed, listOf("cache_control")))
    }

    @Test
    fun `a Mistral 422 with its detail list inside message counts, the echo in input doesn't`() {
        val mistral = """{"object":"error","message":{"detail":[{"type":"extra_forbidden","loc":["body","stream_options"],"msg":"Extra inputs are not permitted","input":{"include_usage":true}}]},"type":"invalid_request_message_error","param":null,"code":null}"""
        assertTrue(FieldRefusal.names(mistral, listOf("stream_options")))
        val echoed = """{"object":"error","message":{"detail":[{"type":"extra_forbidden","loc":["body","foo"],"msg":"Extra inputs are not permitted","input":{"stream_options":{"include_usage":true}}}]},"type":"invalid_request_message_error"}"""
        assertFalse(FieldRefusal.names(echoed, listOf("stream_options")))
    }

    @Test
    fun `OpenRouter's wrapped provider error is read from metadata raw, JSON or text`() {
        val json = """{"error":{"message":"Provider returned error","code":400,"metadata":{"raw":"{\"error\":{\"message\":\"Unknown parameter: 'messages[0].content[0].cache_control'.\",\"type\":\"invalid_request_error\"}}","provider_name":"Azure"}}}"""
        assertTrue(FieldRefusal.names(json, listOf("cache_control")))
        val text = """{"error":{"message":"Provider returned error","code":400,"metadata":{"raw":"session_id is not supported by this provider","provider_name":"Groq"}}}"""
        assertTrue(FieldRefusal.names(text, listOf("session_id")))
        // A raw error about something else that merely mentions the field.
        val other = """{"error":{"message":"Provider returned error","code":400,"metadata":{"raw":"{\"detail\":[{\"type\":\"missing\",\"loc\":[\"body\",\"model\"],\"msg\":\"Field required\",\"input\":{\"session_id\":\"x\"}}]}"}}}"""
        assertFalse(FieldRefusal.names(other, listOf("session_id")))
    }

    @Test
    fun `the FastAPI echo still never counts`() {
        assertFalse(FieldRefusal.names(ECHOED_422, listOf("stream_options", "cache_control", "session_id")))
    }

    private companion object {
        /** vLLM refusing `reasoning_effort: xhigh`: the printed pydantic error, with no `param`. */
        const val VLLM_LITERAL = """{"object":"error","message":"[{'type': 'literal_error', 'loc': ('body', 'reasoning_effort'), 'msg': \"Input should be 'low', 'medium' or 'high'\", 'input': 'xhigh', 'ctx': {'expected': \"'low', 'medium' or 'high'\"}}]","type":"BadRequestError","param":null,"code":400}"""

        /** vLLM / FastAPI: a message without content, with the request (and its optional fields) echoed back. */
        const val ECHOED_422 = """{"detail":[{"type":"missing","loc":["body","messages",0,"content"],"msg":"Field required",""" +
            """"input":{"model":"local","stream":true,"stream_options":{"include_usage":true},"session_id":"chat-1",""" +
            """"messages":[{"role":"system","content":[{"type":"text","text":"s","cache_control":{"type":"ephemeral"}}]}]}}]}"""
    }
}
