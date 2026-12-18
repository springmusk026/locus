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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Requests rebuilt for another provider (#526), reasoning sent back to interleaved-thinking models (#527) and
 * refused fields remembered (#528), from the December audit.
 */
class ProviderAdapterAuditTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private fun msg(id: String, role: Role, parts: List<Part>, format: ApiFormat? = null, raw: String? = null) =
        Message(id, "c", role, parts, 0, format, raw)

    private val kimiCall = Part.ToolCall("functions.read_file:0", "read_file", """{"path":"a"}""")

    /** A Kimi turn (Chat Completions) and its result, then the user's next message. */
    private val kimiHistory = listOf(
        msg("u1", Role.USER, listOf(Part.Text("read a"))),
        msg("a1", Role.ASSISTANT, listOf(kimiCall), ApiFormat.OPENAI_CHAT),
        msg("t1", Role.TOOL, listOf(Part.ToolResult(kimiCall.id, "read_file", "contents"))),
        msg("u2", Role.USER, listOf(Part.Text("thanks"))),
    )

    private val anthropic = AnthropicChatModel(
        RecordingEngine(body = "").client,
        ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"),
        "k",
    )

    private fun chat(baseUrl: String, model: String, client: HttpClient = RecordingEngine(body = "").client) =
        OpenAiChatModel(client, ProviderConfig("p", "P", ApiFormat.OPENAI_CHAT, baseUrl, model), "k")

    private val anthropicId = Regex("^[a-zA-Z0-9_-]+$")

    // ---- #526: tool-call ids and empty results --------------------------------------------------

    @Test
    fun `a Kimi call replayed to Anthropic gets an id it accepts, and its result the same one`() {
        val wire = anthropic.toWireMessages(kimiHistory)
        val use = wire[1].jsonObject["content"]!!.jsonArray.single().jsonObject
        val result = wire[2].jsonObject["content"]!!.jsonArray.first().jsonObject
        val id = use["id"]!!.jsonPrimitive.content
        assertTrue(anthropicId.matches(id), id)
        assertEquals(id, result["tool_use_id"]!!.jsonPrimitive.content)
        // The same id maps the same way on the next request, so the prompt cache holds.
        assertEquals(id, anthropic.toWireMessages(kimiHistory)[1].jsonObject["content"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a Kimi call replayed to Gemini keeps its id on the call and the result, with the dummy signature`() {
        val gemini = GeminiChatModel(RecordingEngine(body = "").client, ProviderConfig("g", "Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-4-neon"), "k")
        val contents = gemini.buildBody(ChatRequest("", kimiHistory, emptyList()))["contents"]!!.jsonArray
        val call = contents[1].jsonObject["parts"]!!.jsonArray.single().jsonObject
        assertEquals(kimiCall.id, call["functionCall"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(GeminiContents.SKIP_SIGNATURE, call["thoughtSignature"]!!.jsonPrimitive.content)
        val result = contents[2].jsonObject["parts"]!!.jsonArray.first().jsonObject["functionResponse"]!!.jsonObject
        assertEquals(kimiCall.id, result["id"]!!.jsonPrimitive.content)
        // The user's next words join the results' turn: roles alternate as Gemini expects.
        assertEquals(listOf("user", "model", "user"), contents.map { it.jsonObject["role"]!!.jsonPrimitive.content })
    }

    @Test
    fun `a native Gemini turn replayed to Gemini's compatible endpoint keeps its signatures as extra_content`() {
        val calls = listOf(Part.ToolCall("fc-1", "read_file", """{"path":"a"}"""), Part.ToolCall("fc-2", "read_file", """{"path":"b"}"""))
        val raw = """{"parts":[{"text":"x","thought":true},{"functionCall":{"name":"read_file","args":{"path":"a"},"id":"fc-1"},"thoughtSignature":"U0lHLTE="},""" +
            """{"functionCall":{"name":"read_file","args":{"path":"b"},"id":"fc-2"}}],"callIds":["fc-1","fc-2"]}"""
        val turn = msg("a", Role.ASSISTANT, calls, ApiFormat.GEMINI, raw)
        fun extras(model: OpenAiChatModel, m: Message) = model.toWireMessages(listOf(m)).single()["tool_calls"]!!.jsonArray.map { it.jsonObject["extra_content"] }
        val compat = chat("https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-neon")
        assertEquals(listOf("""{"google":{"thought_signature":"U0lHLTE="}}""", null), extras(compat, turn).map { it?.toString() })
        // A first call without a signature (Gemini 2.5 puts it on the first part of any type) gets the documented dummy.
        val unsigned = turn.copy(rawPayload = raw.replace(""","thoughtSignature":"U0lHLTE="""", ""))
        assertEquals(listOf("""{"google":{"thought_signature":"skip_thought_signature_validator"}}""", null), extras(compat, unsigned).map { it?.toString() })
        // Any other host gets no extra_content from a Gemini turn, as before.
        assertEquals(listOf(null, null), extras(chat("https://openrouter.ai/api/v1", "google/gemini-4-neon"), turn))
    }

    @Test
    fun `ids that already fit go as they are, and a replayed native turn with a foreign id is fitted the same way`() {
        val own = Part.ToolCall("toolu_01ABC", "read_file", "{}")
        val history = listOf(
            msg("u", Role.USER, listOf(Part.Text("hi"))),
            msg("a", Role.ASSISTANT, listOf(own), ApiFormat.OPENAI_CHAT),
            msg("t", Role.TOOL, listOf(Part.ToolResult(own.id, "read_file", "x"))),
        )
        assertEquals("toolu_01ABC", anthropic.toWireMessages(history)[1].jsonObject["content"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        // An Anthropic-compatible server (Kimi's) stored its own ids in the raw blocks.
        val raw = """[{"type":"tool_use","id":"functions.read_file:0","name":"read_file","input":{"path":"a"}}]"""
        val native = kimiHistory.toMutableList().also { it[1] = msg("a1", Role.ASSISTANT, listOf(kimiCall), ApiFormat.ANTHROPIC_MESSAGES, raw) }
        val wire = anthropic.toWireMessages(native)
        val id = wire[1].jsonObject["content"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(WireIds.anthropic(kimiCall.id), id)
        assertEquals(id, wire[2].jsonObject["content"]!!.jsonArray.first().jsonObject["tool_use_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an empty error result goes to Anthropic as no output, and an empty ordinary one as it always did`() {
        val call = Part.ToolCall("toolu_1", "run", "{}")
        fun content(result: Part.ToolResult) = anthropic.toWireMessages(
            listOf(msg("u", Role.USER, listOf(Part.Text("go"))), msg("a", Role.ASSISTANT, listOf(call), ApiFormat.OPENAI_CHAT), msg("t", Role.TOOL, listOf(result))),
        )[2].jsonObject["content"]!!.jsonArray.first().jsonObject["content"]!!.jsonPrimitive.content
        assertEquals(EmptyContent.NO_OUTPUT, content(Part.ToolResult(call.id, "run", "", isError = true)))
        assertEquals("", content(Part.ToolResult(call.id, "run", "")))
    }

    @Test
    fun `Mistral gets nine-letter ids on its own API and for its models elsewhere, matched with their results`() {
        val call = Part.ToolCall("toolu_01ABCDEF", "read_file", "{}")
        val history = listOf(
            msg("u", Role.USER, listOf(Part.Text("hi"))),
            msg("a", Role.ASSISTANT, listOf(call), ApiFormat.ANTHROPIC_MESSAGES),
            msg("t", Role.TOOL, listOf(Part.ToolResult(call.id, "read_file", "x"))),
        )
        listOf(chat("https://api.mistral.ai/v1", "mistral-large-latest"), chat("https://openrouter.ai/api/v1", "mistralai/devstral-medium")).forEach { model ->
            val wire = model.toWireMessages(history)
            val id = wire[1]["tool_calls"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
            assertTrue(Regex("^[a-zA-Z0-9]{9}$").matches(id), id)
            assertEquals(id, wire[2]["tool_call_id"]!!.jsonPrimitive.content)
        }
        // Another host and model: as stored.
        assertEquals(call.id, chat("https://api.groq.com/openai/v1", "llama-4").toWireMessages(history)[1]["tool_calls"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `OpenAI gets ids of forty characters at most`() {
        val long = "x".repeat(81)
        assertTrue(WireIds.openAi(long).length <= 40)
        assertEquals("call_abc", WireIds.openAi("call_abc"))
        assertEquals(WireIds.Rule.OPENAI, WireIds.chatRule("https://api.openai.com/v1", "gpt-6"))
        assertEquals(WireIds.Rule.AS_IS, WireIds.chatRule("http://192.168.1.5:11434/v1", "qwen3"))
        assertNotEquals(WireIds.mistral("a"), WireIds.mistral("b"))
    }

    // ---- #527: reasoning sent back ---------------------------------------------------------------

    private fun reasoningStream(vararg deltas: String) = sse(
        *deltas.map { null to """{"choices":[{"delta":$it}]}""" }.toTypedArray(),
        null to """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_0","function":{"name":"read_file","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
        null to "[DONE]",
    )

    private suspend fun turn(model: OpenAiChatModel) = assertIs<ChatEvent.Completed>(model.stream(ChatRequest("s", kimiHistory.take(1), emptyList())).toList().last()).turn

    private fun replayed(model: OpenAiChatModel, turn: AssistantTurn): JsonObject {
        val call = turn.toolCalls.single()
        val history = listOf(
            kimiHistory[0],
            msg("a", Role.ASSISTANT, listOf(Part.Reasoning("shown"), call), turn.format, turn.rawPayload),
            msg("t", Role.TOOL, listOf(Part.ToolResult(call.id, "read_file", "x"))),
        )
        return model.toWireMessages(history.map { it.forModel() })[1]
    }

    @Test
    fun `DeepSeek's reasoning_content goes back on the turn that made the call, only to the model that wrote it`() = runTest {
        val body = reasoningStream("""{"reasoning_content":"I should "}""", """{"reasoning_content":"read a."}""")
        val deepseek = chat("https://api.deepseek.com", "deepseek-v4-pro", RecordingEngine(body = body).client)
        val turn = turn(deepseek)
        assertEquals("I should read a.", replayed(deepseek, turn)["reasoning_content"]!!.jsonPrimitive.content)
        // Another model on the same host, or another host, never gets it.
        assertNull(replayed(chat("https://api.deepseek.com", "deepseek-v4-flash"), turn)["reasoning_content"])
        assertNull(replayed(chat("https://api.groq.com/openai/v1", "deepseek-v4-pro"), turn)["reasoning_content"])
    }

    @Test
    fun `hosts that don't document it keep no reasoning and send none`() = runTest {
        val body = reasoningStream("""{"reasoning":"thinking"}""")
        val groq = chat("https://api.groq.com/openai/v1", "qwen3", RecordingEngine(body = body).client)
        val turn = turn(groq)
        assertNull(turn.rawPayload)
        val wire = replayed(groq, turn)
        assertFalse("reasoning" in wire || "reasoning_content" in wire)
    }

    @Test
    fun `OpenRouter's reasoning_details are joined chunk by chunk and go back as they came`() = runTest {
        val body = reasoningStream(
            """{"reasoning":"Let","reasoning_details":[{"type":"reasoning.text","text":"Let","index":0,"format":"anthropic-claude-v1"}]}""",
            """{"reasoning":" me","reasoning_details":[{"type":"reasoning.text","text":" me","index":0}]}""",
            """{"reasoning_details":[{"type":"reasoning.text","signature":"sig","index":0}]}""",
        )
        val router = chat("https://openrouter.ai/api/v1", "anthropic/claude-opus-5.5", RecordingEngine(body = body).client)
        val details = replayed(router, turn(router))["reasoning_details"]!!.jsonArray.single().jsonObject
        assertEquals("Let me", details["text"]!!.jsonPrimitive.content)
        assertEquals("sig", details["signature"]!!.jsonPrimitive.content)
        assertEquals("anthropic-claude-v1", details["format"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a server that refuses the reasoning sent back gets the request without it, and from then on`() = runTest {
        val body = reasoningStream("""{"reasoning_content":"think"}""")
        val first = turn(chat("https://api.moonshot.ai/v1", "kimi-k3", RecordingEngine(body = body).client))
        val history = listOf(
            kimiHistory[0],
            msg("a", Role.ASSISTANT, listOf(first.toolCalls.single()), first.format, first.rawPayload),
            msg("t", Role.TOOL, listOf(Part.ToolResult(first.toolCalls.single().id, "read_file", "x"))),
        )
        val bodies = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            bodies += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            if ("reasoning_content" in bodies.last()) {
                respond(ByteReadChannel("""{"error":{"message":"Unknown field: messages[1].reasoning_content"}}"""), HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond(ByteReadChannel(sse(null to """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""", null to "[DONE]")), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        })
        val kimi = chat("https://api.moonshot.ai/v1", "kimi-k3", client)
        assertIs<ChatEvent.Completed>(kimi.stream(ChatRequest("s", history, emptyList())).toList().last())
        assertEquals(2, bodies.size)
        kimi.stream(ChatRequest("s", history, emptyList())).toList()
        assertEquals(3, bodies.size, "the next request goes without it at once")
    }

    @Test
    fun `DeepSeek asking for reasoning that's missing isn't taken as a refusal of it`() {
        assertFalse(ChatReasoning.refuses("""{"error":{"message":"The reasoning_content in the thinking mode must be passed back to the API."}}"""))
        assertTrue(ChatReasoning.refuses("""{"error":{"message":"Extra inputs are not permitted: reasoning_content"}}"""))
    }

    // ---- #528: refusals remembered -----------------------------------------------------------------

    @Test
    fun `a refused stream_options costs one extra request, not one per request`() = runTest {
        val bodies = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            bodies += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            if ("stream_options" in bodies.last()) {
                respond(ByteReadChannel("""{"error":{"message":"Unknown parameter: 'stream_options'."}}"""), HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond(ByteReadChannel(sse(null to """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""", null to "[DONE]")), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        })
        val request = ChatRequest("s", kimiHistory.take(1), emptyList())
        repeat(3) { chat("http://192.168.1.5:8080/v1", "local", client).stream(request).toList() }
        assertEquals(4, bodies.size)
        // Another model on the same server still gets it.
        chat("http://192.168.1.5:8080/v1", "other", client).stream(request).toList()
        assertTrue("stream_options" in bodies[4])
    }

    @Test
    fun `a refused effort level is remembered for that level only`() = runTest {
        val bodies = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            bodies += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            if ("\"xhigh\"" in bodies.last()) {
                respond(ByteReadChannel("""{"error":{"message":"Unsupported value: 'reasoning_effort' does not support 'xhigh'","param":"reasoning_effort"}}"""), HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond(ByteReadChannel(sse(null to """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""", null to "[DONE]")), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        })
        fun model(level: String) = OpenAiChatModel(client, ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "gpt-6", effort = level), "k")
        val request = ChatRequest("s", kimiHistory.take(1), emptyList())
        model("xhigh").stream(request).toList()
        model("xhigh").stream(request).toList()
        assertEquals(3, bodies.size)
        model("high").stream(request).toList()
        assertTrue("\"high\"" in bodies.last())
    }

    @Test
    fun `an error about reasoning sent back doesn't cost the effort setting`() = runTest {
        val bodies = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            bodies += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            if (bodies.size == 1) {
                respond(ByteReadChannel("""{"error":{"message":"reasoning_content is required","param":"reasoning_content"}}"""), HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond(ByteReadChannel(sse(null to """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""", null to "[DONE]")), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        })
        val model = OpenAiChatModel(client, ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "gpt-6", effort = "high"), "k")
        val request = ChatRequest("s", kimiHistory.take(1), emptyList())
        runCatching { model.stream(request).toList() }
        model.stream(request).toList()
        assertTrue(bodies.all { "\"high\"" in it }, "effort is neither dropped nor remembered as refused")
    }
}
