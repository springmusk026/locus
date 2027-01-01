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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Fast mode (#901, docs/design/cost.md): what each API is asked and what happens when it says no. */
class FastSpeedTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val request = ChatRequest("", listOf(Message("u1", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())
    private val claude = ProviderConfig("p", "P", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5", fast = true)
    private val responses = ProviderConfig("p", "P", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6.2-sol", fast = true)
    private val chat = responses.copy(format = ApiFormat.OPENAI_CHAT)

    private val claudeReply = sse(
        "message_start" to """{"type":"message_start","message":{"usage":{"input_tokens":10,"output_tokens":1,"speed":"fast"}}}""",
        "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
        "content_block_stop" to """{"type":"content_block_stop","index":0}""",
        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""",
        "message_stop" to """{"type":"message_stop"}""",
    )
    private val responsesReply = sse(null to """{"type":"response.completed","response":{"status":"completed","service_tier":"default","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":10,"output_tokens":5}}}""")
    private val chatReply = sse(null to """{"service_tier":"priority","choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}""", null to "[DONE]")

    /** Answers with each of [replies] in turn, the last one for good, and keeps what was sent. */
    private class Server(vararg replies: Pair<Int, String>) {
        val bodies = mutableListOf<JsonObject>()
        val client = HttpClient(
            MockEngine { r ->
                bodies += LlmJson.parseToJsonElement((r.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                val (status, body) = replies[minOf(bodies.size, replies.size) - 1]
                respond(body, HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, if (status == 200) "text/event-stream" else "application/json"))
            },
        )
    }

    private fun sent(config: ProviderConfig) = ChatModels.create(RecordingEngine(body = "").client, config, "k").wireBody(request)!!

    private suspend fun Server.ask(config: ProviderConfig) =
        ChatModels.create(client, config, "k").stream(request).toList().filterIsInstance<ChatEvent.Completed>().single().turn

    private val fast = JsonPrimitive("fast")

    @Test
    fun `asked only when it is on and the model has it`() {
        assertEquals(fast, sent(claude)["speed"])
        for (config in listOf(responses, chat)) assertEquals(fast, sent(config)["service_tier"])
        for (config in listOf(claude.copy(fast = false), claude.copy(model = "claude-sonnet-5-5"), claude.copy(maxOutputTokens = 60))) assertNull(sent(config)["speed"])
        for (config in listOf(responses.copy(fast = false), responses.copy(model = "gpt-5.5-pro"), chat.copy(baseUrl = "https://openrouter.ai/api/v1"))) {
            assertNull(sent(config)["service_tier"])
        }
    }

    @Test
    fun `the user's own field is sent instead`() {
        val own = JsonObject(mapOf("service_tier" to JsonPrimitive("flex")))
        assertEquals(JsonPrimitive("flex"), OpenAiResponsesModel(HttpClient(MockEngine { respond("") }), responses, "k", fields = own).wireBody(request)!!["service_tier"])
        assertEquals(JsonPrimitive("flex"), OpenAiChatModel(HttpClient(MockEngine { respond("") }), chat, "k", fields = own).wireBody(request)!!["service_tier"])
    }

    @Test
    fun `no room for fast mode sends the request again at the normal speed, and the next ones too`() = runTest {
        for (status in listOf(429, 529)) {
            RejectedFields.clear()
            val server = Server(status to """{"type":"error","error":{"type":"rate_limit_error","message":"Fast mode rate limit"}}""", 200 to claudeReply)
            server.ask(claude)
            server.ask(claude)
            assertEquals(listOf(fast, null, null), server.bodies.map { it["speed"] }, "$status")
            assertEquals(server.bodies[0] - "speed", server.bodies[1] as Map<*, *>)
        }
    }

    @Test
    fun `a limit at the normal speed isn't tried twice`() = runTest {
        val server = Server(429 to """{"type":"error","error":{"type":"rate_limit_error","message":"Rate limit"}}""")
        assertFailsWith<LlmException> { server.ask(claude.copy(fast = false)) }
        assertEquals(1, server.bodies.size)
    }

    @Test
    fun `a refused field is left out`() = runTest {
        val noSpeed = """{"type":"error","error":{"type":"invalid_request_error","message":"speed: fast mode is not supported for this model"}}"""
        val noTier = """{"error":{"message":"Invalid value: 'fast'.","type":"invalid_request_error","param":"service_tier","code":"invalid_value"}}"""
        for ((config, error, reply) in listOf(Triple(claude, noSpeed, claudeReply), Triple(responses, noTier, responsesReply), Triple(chat, noTier, chatReply))) {
            RejectedFields.clear()
            val server = Server(400 to error, 200 to reply)
            server.ask(config)
            assertEquals(listOf(fast, null), server.bodies.map { it["speed"] ?: it["service_tier"] }, config.format.name)
        }
    }
}
