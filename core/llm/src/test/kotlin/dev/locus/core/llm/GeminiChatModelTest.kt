package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The native Gemini adapter's request and reply (https://aistudio.google.com/api-reference/generate-content). */
class GeminiChatModelTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val config = ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-4-neon", effort = "high", maxOutputTokens = 32_000)
    private val schema = LlmJson.parseToJsonElement("""{"type":"object","properties":{"path":{"type":["string","null"]}},"required":["path"]}""") as JsonObject
    private val tools = listOf(ToolSpec("read_file", "Read a file", schema), ToolSpec("list_files", "List files", JsonObject(mapOf("type" to JsonPrimitive("object")))))
    private val request = ChatRequest("You are Locus.", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), tools)

    private fun model(engine: RecordingEngine, cfg: ProviderConfig = config) = GeminiChatModel(engine.client, cfg, "fake-gemini-key")

    private fun body(engine: RecordingEngine) = LlmJson.parseToJsonElement(engine.lastBody()).jsonObject

    private val done = """{"candidates":[{"content":{"role":"model","parts":[{"text":""}]},"finishReason":"STOP"}]}"""

    @Test
    fun `the request goes to streamGenerateContent with the key in a header and the documented body`() = runTest {
        val engine = RecordingEngine(body = sse(null to done))
        model(engine).stream(request).toList()
        val sent = engine.requests.single()
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-4-neon:streamGenerateContent?alt=sse", sent.url.toString())
        assertEquals("fake-gemini-key", sent.headers["x-goog-api-key"])
        assertNull(sent.headers["Authorization"])
        assertFalse("fake-gemini-key" in sent.url.toString(), "the key never goes in the URL")

        val b = body(engine)
        assertEquals("""[{"role":"user","parts":[{"text":"hi"}]}]""", b["contents"].toString())
        assertEquals("""{"parts":[{"text":"You are Locus."}]}""", b["systemInstruction"].toString())
        val declarations = b["tools"]!!.jsonArray.single().jsonObject["functionDeclarations"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("list_files", "read_file"), declarations.map { it["name"]!!.jsonPrimitive.content }, "sorted, so the prefix stays the same")
        // JSON Schema as it is: a type list with null stays one (parametersJsonSchema, not the OpenAPI `parameters`).
        assertEquals(schema, declarations[1]["parametersJsonSchema"])
        assertNull(declarations[1]["parameters"])
        assertEquals("""{"maxOutputTokens":32000,"thinkingConfig":{"includeThoughts":true,"thinkingLevel":"high"}}""", b["generationConfig"].toString())
        // Nothing for the cache: Gemini caches implicitly.
        assertFalse("cache" in engine.lastBody().lowercase())
    }

    @Test
    fun `a blank effort sends no level, and Gemini 2_5 gets a budget instead of a level`() = runTest {
        val blank = RecordingEngine(body = sse(null to done))
        model(blank, config.copy(effort = "")).stream(request).toList()
        assertEquals("""{"includeThoughts":true}""", body(blank)["generationConfig"]!!.jsonObject["thinkingConfig"].toString())

        val flash = RecordingEngine(body = sse(null to done))
        model(flash, config.copy(model = "gemini-2.5-flash-lite", effort = "low")).stream(request).toList()
        val thinking = body(flash)["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
        assertEquals(1024, thinking["thinkingBudget"]!!.jsonPrimitive.content.toInt())
        assertNull(thinking["thinkingLevel"], "never both: that's a 400")

        // A model without thinking gets no thinkingConfig at all.
        val old = RecordingEngine(body = sse(null to done))
        model(old, config.copy(model = "gemini-2.0-flash")).stream(request).toList()
        assertNull(body(old)["generationConfig"]!!.jsonObject["thinkingConfig"])
    }

    @Test
    fun `thinking levels fit what each model takes`() {
        assertEquals("high", GeminiThinking.level("gemini-4-carbon", "max"))
        assertEquals("xhigh", GeminiThinking.level("gemini-4-neon", "max"))
        assertEquals("low", GeminiThinking.level("gemini-4-hydrogen", "none"))
        assertEquals("minimal", GeminiThinking.level("gemini-3.6-flash", "none"))
        assertEquals("low", GeminiThinking.level("gemini-3-pro-preview", "medium"))
        assertEquals("minimal", GeminiThinking.level("gemini-3.1-flash-lite-image", "medium"))
        assertEquals("medium", GeminiThinking.level("models/gemini-5-ultra", "medium"))
        assertNull(GeminiThinking.level("gemini-4-neon", ""))
    }

    @Test
    fun `only the models the budget table lists get a budget, and retired 2_5 ids get their replacement's levels`() {
        // The thinking guide's thinkingBudget table: 2.5 Flash-Lite (and its previews), Robotics-ER 1.6, 2.5 Flash Live native audio.
        for (id in listOf("gemini-2.5-flash-lite", "gemini-2.5-flash-lite-preview-09-2025", "gemini-robotics-er-1.6-preview", "gemini-2.5-flash-native-audio-preview-09-2025")) {
            assertEquals("""{"thinkingBudget":0}""", GeminiThinking.config(id, GeminiThinking.level(id, "none"), thoughts = false).toString(), id)
        }
        // gemini-2.5-pro now routes to gemini-3.8-flash, which can't turn thinking off: its lowest level, never a budget of 0.
        assertEquals("""{"thinkingLevel":"low"}""", GeminiThinking.config("gemini-2.5-pro", GeminiThinking.level("gemini-2.5-pro", "none"), thoughts = false).toString())
        // gemini-2.5-flash routes to gemini-3.5-flash-lite (minimal to high).
        assertEquals("""{"thinkingLevel":"minimal"}""", GeminiThinking.config("gemini-2.5-flash", GeminiThinking.level("gemini-2.5-flash", "none"), thoughts = false).toString())
        assertEquals("high", GeminiThinking.level("gemini-2.5-pro", "max"))
    }

    @Test
    fun `text and thought parts stream, and usage counts cached and thinking tokens`() = runTest {
        val stream = sse(
            null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"Planning","thought":true}]}}],"usageMetadata":{"promptTokenCount":1200,"cachedContentTokenCount":1000}}""",
            null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"Hel"}]}}]}""",
            null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"lo."}]}}]}""",
            null to """{"candidates":[{"content":{"role":"model","parts":[{"text":"","thoughtSignature":"U0lH"}]},"finishReason":"STOP"}],""" +
                """"usageMetadata":{"promptTokenCount":1200,"cachedContentTokenCount":1000,"candidatesTokenCount":40,"thoughtsTokenCount":60,"toolUsePromptTokenCount":5,"totalTokenCount":1305}}""",
        )
        val events = model(RecordingEngine(body = stream)).stream(request).toList()
        assertEquals(listOf<ChatEvent>(ChatEvent.ReasoningDelta("Planning"), ChatEvent.TextDelta("Hel"), ChatEvent.TextDelta("lo.")), events.filter { it is ChatEvent.ReasoningDelta || it is ChatEvent.TextDelta })
        assertEquals(TokenUsage(input = 1200, output = 0, cacheRead = 1000), (events.first { it is ChatEvent.UsageSoFar } as ChatEvent.UsageSoFar).usage)
        val turn = assertIs<ChatEvent.Completed>(events.last()).turn
        assertEquals("Hello.", turn.text)
        assertEquals(StopReason.END_TURN, turn.stopReason)
        assertEquals(ApiFormat.GEMINI, turn.format)
        // Thinking is billed as output; tool-use prompt tokens are input.
        val usage = TokenUsage(input = 1205, output = 100, cacheRead = 1000, reasoning = 60)
        assertEquals(usage, turn.usage)
        // At $2 in, $0.20 cached, $12 out per million: 205 fresh + 1000 cached + 100 out.
        assertEquals((205 * 2.0 + 1000 * 0.2 + 100 * 12.0) / 1_000_000, ModelPrice(2.0, 12.0, cacheRead = 0.2).cost(usage), 1e-12)
        // The text pieces joined; the empty part with the signature kept as its own part.
        val parts = LlmJson.parseToJsonElement(turn.rawPayload!!).jsonObject["parts"]!!.jsonArray
        assertEquals("""[{"text":"Planning","thought":true},{"text":"Hello."},{"text":"","thoughtSignature":"U0lH"}]""", parts.toString())
    }

    @Test
    fun `a function call round trip sends the call back with its signature and the result with the call's id`() = runTest {
        val stream = sse(
            null to """{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"read_file","args":{"path":"a.txt"},"id":"fc-1"},"thoughtSignature":"SIG_A"},""" +
                """{"functionCall":{"name":"list_files","args":{},"id":"fc-2"}}]},"finishReason":"STOP"}]}""",
        )
        val engine = RecordingEngine(body = stream)
        val gemini = model(engine)
        val events = gemini.stream(request).toList()
        assertTrue(ChatEvent.ToolCallStarted("fc-1", "read_file") in events && ChatEvent.ToolCallStarted("fc-2", "list_files") in events)
        val turn = assertIs<ChatEvent.Completed>(events.last()).turn
        assertEquals(StopReason.TOOL_USE, turn.stopReason)
        assertEquals(listOf(Part.ToolCall("fc-1", "read_file", """{"path":"a.txt"}"""), Part.ToolCall("fc-2", "list_files", "{}")), turn.toolCalls)

        val history = request.messages + listOf(
            Message("a", "c", Role.ASSISTANT, turn.toolCalls, 1, ApiFormat.GEMINI, turn.rawPayload),
            Message(
                "t", "c", Role.TOOL,
                listOf(Part.ToolResult("fc-1", "read_file", "hello"), Part.ToolResult("fc-2", "list_files", "nope", isError = true)), 2,
            ),
        )
        val contents = gemini.buildBody(request.copy(messages = history))["contents"]!!.jsonArray
        assertEquals(listOf("user", "model", "user"), contents.map { it.jsonObject["role"]!!.jsonPrimitive.content })
        assertEquals(
            """[{"functionCall":{"name":"read_file","args":{"path":"a.txt"},"id":"fc-1"},"thoughtSignature":"SIG_A"},{"functionCall":{"name":"list_files","args":{},"id":"fc-2"}}]""",
            contents[1].jsonObject["parts"].toString(),
        )
        // Both results in one user turn after both calls (interleaving them is a 400).
        assertEquals(
            """[{"functionResponse":{"name":"read_file","response":{"output":"hello"},"id":"fc-1"}},{"functionResponse":{"name":"list_files","response":{"error":"nope"},"id":"fc-2"}}]""",
            contents[2].jsonObject["parts"].toString(),
        )
    }

    @Test
    fun `calls without an id get fresh ones, and their results go back without an id`() = runTest {
        val stream = sse(null to """{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"list_files","args":{}}}]},"finishReason":"STOP"}]}""")
        val gemini = model(RecordingEngine(body = stream), config.copy(model = "gemini-2.5-flash"))
        val turn = (gemini.stream(request).toList().last() as ChatEvent.Completed).turn
        val id = turn.toolCalls.single().id
        assertTrue(id.startsWith("call_"), id)
        val history = request.messages + listOf(
            Message("a", "c", Role.ASSISTANT, turn.toolCalls, 1, ApiFormat.GEMINI, turn.rawPayload),
            Message("t", "c", Role.TOOL, listOf(Part.ToolResult(id, "list_files", "")), 2),
        )
        val contents = gemini.buildBody(request.copy(messages = history))["contents"]!!.jsonArray
        // Stored without a signature (Gemini 2.5), so replayed with the dummy one Gemini 3 and 4 accept.
        assertEquals("""[{"functionCall":{"name":"list_files","args":{}},"thoughtSignature":"skip_thought_signature_validator"}]""", contents[1].jsonObject["parts"].toString())
        assertEquals("""[{"functionResponse":{"name":"list_files","response":{"output":"(no output)"}}}]""", contents[2].jsonObject["parts"].toString())
    }

    @Test
    fun `wireBody rebuilds the same body the stream sends`() = runTest {
        val engine = RecordingEngine(body = sse(null to done))
        val gemini = model(engine)
        gemini.stream(request).toList()
        assertEquals(body(engine), gemini.wireBody(request))
    }
}
