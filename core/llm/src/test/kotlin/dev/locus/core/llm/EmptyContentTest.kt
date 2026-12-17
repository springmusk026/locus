package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Empty turns and parts on the wire (#494): a reply that was all reasoning, stored before the fix, went out as an
 * assistant message with `content: null` and no `tool_calls`, which strict providers refuse on every request.
 */
class EmptyContentTest {
    /** Refusals are remembered per provider until restart (RejectedFields): each test starts from none. */
    @kotlin.test.BeforeTest
    @kotlin.test.AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val config = ProviderConfig("p", "UncensoredLabs", ApiFormat.OPENAI_CHAT, "https://api.example.test/v1", "qwen4-35b", requiresKey = false)
    private val model = OpenAiChatModel(HttpClient(MockEngine { respond("") }), config, null)

    private fun user(id: String, text: String, vararg more: Part) = Message(id, "c", Role.USER, listOf(Part.Text(text)) + more, 0)
    private fun assistant(id: String, vararg parts: Part, format: ApiFormat? = ApiFormat.OPENAI_CHAT) = Message(id, "c", Role.ASSISTANT, parts.toList(), 0, format)
    private fun results(id: String, vararg parts: Part.ToolResult) = Message(id, "c", Role.TOOL, parts.toList(), 0)
    private val note = ModeNote.wrap("Before you finish: the checklist has open items.")

    private fun JsonObject.role() = this["role"]!!.jsonPrimitive.content
    private fun JsonObject.content() = this["content"]

    @Test
    fun `a stored reasoning-only turn is not sent, and the note after it joins the user's message`() {
        // The 0.3.0 shape: the reply's only part is its reasoning, which forModel strips.
        val history = listOf(user("u", "hi"), assistant("a", Part.Reasoning("Let me think about it…", 900)), user("n", note))
        val wire = model.toWireMessages(history.map { it.forModel() })

        // One user message, so the roles still alternate where the dropped turn stood (Gemma and Mistral templates insist).
        assertEquals(listOf("user"), wire.map { it.role() })
        assertEquals("hi$note", wire.single().content()!!.jsonPrimitive.content, "the note brings its own blank line")
    }

    @Test
    fun `assistant turns with blank or whitespace-only text and no calls are dropped`() {
        for (text in listOf("", "\n\n", "  ")) {
            val wire = model.toWireMessages(listOf(user("u", "hi"), assistant("a", Part.Text(text)), user("v", "and?")))
            assertEquals(listOf("user"), wire.map { it.role() }, "text ${text.length} chars")
            assertEquals("hi\n\nand?", wire.single().content()!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `a tool-call-only turn has null content by default and an empty string in the strict shape`() {
        val call = Part.ToolCall("call_a", "list_files", "{}")
        val history = listOf(user("u", "hi"), assistant("a", Part.Text("\n\n"), call), results("t", Part.ToolResult("call_a", "list_files", "a.txt")))

        assertEquals(JsonPrimitive("\n\n"), model.toWireMessages(history)[1].content(), "sent as stored, so the chat keeps its bytes")
        assertEquals(JsonPrimitive(""), model.toWireMessages(history, strictContent = true)[1].content(), "whitespace alone is no text in the strict shape")
        val bare = listOf(user("u", "hi"), assistant("a", call), results("t", Part.ToolResult("call_a", "list_files", "a.txt")))
        assertEquals(JsonNull, model.toWireMessages(bare)[1].content())
        assertEquals(JsonPrimitive(""), model.toWireMessages(bare, strictContent = true)[1].content())
        assertEquals("call_a", model.toWireMessages(history, strictContent = true)[1]["tool_calls"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an empty tool result says no output, an error keeps its text`() {
        val history = listOf(
            assistant("a", Part.ToolCall("c1", "run_command", "{}"), Part.ToolCall("c2", "run_command", "{}"), Part.ToolCall("c3", "run_command", "{}")),
            results("t", Part.ToolResult("c1", "run_command", ""), Part.ToolResult("c2", "run_command", " \n"), Part.ToolResult("c3", "run_command", "", isError = true)),
        )
        val tools = model.toWireMessages(history).filter { it.role() == "tool" }.map { it.content()!!.jsonPrimitive.content }
        assertEquals(listOf(EmptyContent.NO_OUTPUT, EmptyContent.NO_OUTPUT, "ERROR: "), tools)
        assertEquals("(no output)", EmptyContent.NO_OUTPUT, "the words a project rule's empty output uses")
    }

    @Test
    fun `an empty user message is dropped, one with only an attachment keeps its image`() {
        val png = File.createTempFile("shot", ".png").apply { writeBytes(byteArrayOf(1, 2, 3)); deleteOnExit() }
        val image = Part.Attachment("shot.png", "image/png", png.absolutePath, "shot.png", 3)
        val history = listOf(
            Message("e", "c", Role.USER, listOf(Part.Text(" ")), 0),
            Message("i", "c", Role.USER, listOf(image), 0),
        )
        val wire = model.toWireMessages(history)

        assertEquals(1, wire.size)
        val parts = wire.single().content()!!.jsonArray
        assertEquals("image_url", parts.single().jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the strict shape merges consecutive user messages, the default keeps them`() {
        val history = listOf(user("u", "hi"), user("v", "are you there?"))
        assertEquals(2, model.toWireMessages(history).size, "a chat with no empty turns keeps its messages")
        val wire = model.toWireMessages(history, strictContent = true)

        assertEquals("user", wire.single().role())
        assertEquals("hi\n\nare you there?", wire.single().content()!!.jsonPrimitive.content)
        // Parts on either side: the text becomes a text part before them.
        val merged = EmptyContent.mergeUsers(
            listOf(
                JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive("look"))),
                JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("image_url"))))))),
            ),
        ).single()
        assertEquals(listOf("text", "image_url"), merged.content()!!.jsonArray.map { it.jsonObject["type"]!!.jsonPrimitive.content })
    }

    @Test
    fun `a history without empty turns is sent exactly as before`() {
        val history = listOf(
            user("u", "hi"),
            assistant("a", Part.Text("Let me look."), Part.ToolCall("call_a", "list_files", "{}")),
            results("t", Part.ToolResult("call_a", "list_files", "a.txt")),
            // Qwen's whitespace before a call: sent as stored.
            assistant("w", Part.Text("\n\n"), Part.ToolCall("call_w", "list_files", "{}")),
            results("tw", Part.ToolResult("call_w", "list_files", "b.txt")),
            assistant("b", Part.ToolCall("call_b", "read_file", "{}")),
            results("r", Part.ToolResult("call_b", "read_file", "x")),
            assistant("c", Part.Text("Done.")),
            user("v", "thanks"),
            user("n", note),
        )
        assertTrue(EmptyContent.sendable(history) === history, "the same list, untouched")
        val wire = LlmJson.encodeToString(JsonArray.serializer(), JsonArray(model.toWireMessages(history)))
        assertEquals(
            """[{"role":"user","content":"hi"},""" +
                """{"role":"assistant","content":"Let me look.","tool_calls":[{"id":"call_a","type":"function","function":{"name":"list_files","arguments":"{}"}}]},""" +
                """{"role":"tool","tool_call_id":"call_a","content":"a.txt"},""" +
                """{"role":"assistant","content":"\n\n","tool_calls":[{"id":"call_w","type":"function","function":{"name":"list_files","arguments":"{}"}}]},""" +
                """{"role":"tool","tool_call_id":"call_w","content":"b.txt"},""" +
                """{"role":"assistant","content":null,"tool_calls":[{"id":"call_b","type":"function","function":{"name":"read_file","arguments":"{}"}}]},""" +
                """{"role":"tool","tool_call_id":"call_b","content":"x"},""" +
                """{"role":"assistant","content":"Done."},""" +
                """{"role":"user","content":"thanks"},""" +
                """{"role":"user","content":${JsonPrimitive(note)}}]""",
            wire,
        )
    }

    @Test
    fun `a chat is strict once a turn in it carries the record`() {
        val plain = listOf(user("u", "hi"), assistant("a", Part.Text("ok")))
        assertFalse(EmptyContent.strict(plain))
        assertTrue(EmptyContent.strict(plain + assistant("b", Part.Text("again"), Part.StrictContent)))
        val body = model.buildBody(ChatRequest("sys", plain + assistant("b", Part.ToolCall("x", "y", "{}"), Part.StrictContent), emptyList()))
        val last = body["messages"]!!.jsonArray.last().jsonObject
        assertEquals(JsonPrimitive(""), last.content())
    }

    @Test
    fun `the refusal words are recognised, other 400s are not`() {
        assertTrue(EmptyContent.refuses("""{"error":{"code":"content_required","message":"Invalid request"}}"""))
        assertTrue(EmptyContent.refuses("messages[3]: Content is required"))
        assertTrue(EmptyContent.refuses("Invalid request: the message at position 2 with role 'assistant' must not be empty"))
        assertTrue(EmptyContent.refuses("empty content in message 4"))
        assertFalse(EmptyContent.refuses("""{"error":{"message":"Invalid schema for function 'x': 'minimum' is not supported"}}"""))
        assertFalse(EmptyContent.refuses("""{"error":{"message":"Unrecognized request argument supplied: stream_options"}}"""))
        assertFalse(EmptyContent.refuses("tools[3].function.description must not be empty"), "a tool's schema, not a message")
        assertFalse(EmptyContent.refuses("Invalid schema: 'enum' must not be empty"))
    }

    // ---- The one retry in the strict shape ------------------------------------------------------------

    private val ok = sse(null to """{"choices":[{"delta":{"content":"Sure."},"finish_reason":"stop"}]}""", null to "[DONE]")
    private val contentRequired = """{"error":{"code":"content_required","message":"Assistant message content is required"}}"""

    /** Answers each POST with the next of [answers] (status, body), the last one repeating. */
    private class Scripted(vararg answers: Pair<HttpStatusCode, String>) {
        private val queue = answers.toList()
        val requests = mutableListOf<HttpRequestData>()
        val client = HttpClient(
            MockEngine { request ->
                requests += request
                val (status, body) = queue[minOf(requests.size - 1, queue.size - 1)]
                val type = if (status == HttpStatusCode.OK) "text/event-stream" else "application/json"
                respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, type))
            },
        )

        fun body(i: Int): JsonObject = LlmJson.parseToJsonElement((requests[i].body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
    }

    private val toolChat = ChatRequest(
        "sys",
        listOf(
            user("u", "list them"),
            assistant("a", Part.ToolCall("call_a", "list_files", "{}")),
            results("t", Part.ToolResult("call_a", "list_files", "a.txt")),
            user("v", "and?"),
        ),
        emptyList(),
    )

    private fun assistantContent(body: JsonObject) = body["messages"]!!.jsonArray.map { it.jsonObject }.first { it.role() == "assistant" }.content()

    @Test
    fun `content_required is retried once in the strict shape, and the turn says so`() = runTest {
        val server = Scripted(HttpStatusCode.BadRequest to contentRequired, HttpStatusCode.OK to ok)
        val events = OpenAiChatModel(server.client, config, null).stream(toolChat).toList()

        assertEquals(2, server.requests.size)
        assertEquals(JsonNull, assistantContent(server.body(0)))
        assertEquals(JsonPrimitive(""), assistantContent(server.body(1)))
        val turn = (events.last() as ChatEvent.Completed).turn
        assertTrue(turn.strictContent)
        assertEquals("Sure.", turn.text)
        assertTrue(events.none { it == ChatEvent.StrictOff }, "strict tools are another matter")
    }

    @Test
    fun `a second refusal fails with words that say what happened`() = runTest {
        val server = Scripted(HttpStatusCode.BadRequest to contentRequired)
        val error = assertFailsWith<LlmException> { OpenAiChatModel(server.client, config, null).stream(toolChat).toList() }

        assertEquals(2, server.requests.size, "one retry, not a loop")
        assertEquals(LlmErrorText.Kind.EMPTY_CONTENT_REFUSED, error.text?.kind)
        assertEquals(listOf("UncensoredLabs", "400"), error.text?.values)
        assertEquals(400, error.httpStatus)
        assertFalse(error.retryable)
        assertEquals(contentRequired, error.rawBody, "the provider's words stay for Details")
        assertTrue("no text" in error.message.orEmpty())
    }

    @Test
    fun `a chat already strict is refused once and fails without another try`() = runTest {
        val server = Scripted(HttpStatusCode.BadRequest to contentRequired)
        val strict = toolChat.copy(messages = toolChat.messages + assistant("b", Part.Text("ok"), Part.StrictContent) + user("w", "more"))
        val error = assertFailsWith<LlmException> { OpenAiChatModel(server.client, config, null).stream(strict).toList() }
        assertEquals(1, server.requests.size)
        assertEquals(LlmErrorText.Kind.EMPTY_CONTENT_REFUSED, error.text?.kind)
    }

    @Test
    fun `any other 400 is not retried`() = runTest {
        val server = Scripted(HttpStatusCode.BadRequest to """{"error":{"message":"Unknown model qwen4-35b"}}""")
        val error = assertFailsWith<LlmException> { OpenAiChatModel(server.client, config, null).stream(toolChat).toList() }
        assertEquals(1, server.requests.size)
        assertEquals(LlmErrorText.Kind.PROVIDER_WORDS, error.text?.kind)
    }

    @Test
    fun `the usage retry comes first, then the strict content one, each once`() = runTest {
        val server = Scripted(
            HttpStatusCode.BadRequest to """{"error":{"message":"Unrecognized request argument supplied: stream_options"}}""",
            HttpStatusCode.BadRequest to contentRequired,
            HttpStatusCode.OK to ok,
        )
        val turn = (OpenAiChatModel(server.client, config, null).stream(toolChat).toList().last() as ChatEvent.Completed).turn

        assertEquals(3, server.requests.size)
        assertTrue("stream_options" in server.body(0))
        assertFalse("stream_options" in server.body(1))
        assertFalse("stream_options" in server.body(2), "the usage option stays off")
        assertEquals(JsonNull, assistantContent(server.body(1)))
        assertEquals(JsonPrimitive(""), assistantContent(server.body(2)))
        assertTrue(turn.strictContent)
    }

    @Test
    fun `a strict-schema refusal doesn't switch to the strict content shape`() = runTest {
        val openAi = config.copy(baseUrl = "https://api.openai.com/v1", model = "gpt-5.2")
        val strictTool = dev.locus.core.model.ToolSpec(
            "list_files", "List files", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("object"))
                put("properties", JsonObject(mapOf("path" to JsonObject(mapOf("type" to JsonPrimitive("string"))))))
                put("required", JsonArray(listOf(JsonPrimitive("path"))))
            },
            strict = true,
        )
        val server = Scripted(
            HttpStatusCode.BadRequest to """{"error":{"message":"Invalid schema for function 'list_files': 'minimum' is not supported"}}""",
            HttpStatusCode.OK to ok,
        )
        val events = OpenAiChatModel(server.client, openAi, null).stream(toolChat.copy(tools = listOf(strictTool))).toList()

        assertEquals(2, server.requests.size)
        assertTrue("\"strict\":true" in server.body(0)["tools"].toString(), "the first request had a strict tool")
        assertEquals(JsonNull, assistantContent(server.body(1)))
        assertTrue(ChatEvent.StrictOff in events)
        assertFalse((events.last() as ChatEvent.Completed).turn.strictContent)
    }

    // ---- Other adapters ----------------------------------------------------------------------------

    @Test
    fun `Anthropic gets no blank text blocks from user or assistant messages`() {
        val anthropic = AnthropicChatModel(HttpClient(MockEngine { respond("") }), config.copy(format = ApiFormat.ANTHROPIC_MESSAGES, model = "claude-opus-5-5"), "k")
        val wire = anthropic.toWireMessages(
            listOf(
                Message("u", "c", Role.USER, listOf(Part.Text("hi"), Part.Text(""), Part.Text(" \n")), 0),
                assistant("a", Part.Text("\n\n"), Part.ToolCall("c1", "list_files", "{}"), format = ApiFormat.OPENAI_CHAT),
                results("t", Part.ToolResult("c1", "list_files", "a.txt")),
                Message("e", "c", Role.USER, listOf(Part.Text("")), 0),
            ),
        )
        val blocks = wire.flatMap { it.jsonObject["content"]!!.jsonArray.map { b -> b.jsonObject } }
        val texts = blocks.filter { it["type"]!!.jsonPrimitive.content == "text" }.map { it["text"]!!.jsonPrimitive.content }
        assertEquals(listOf("hi"), texts)
        assertEquals(listOf("user", "assistant", "user"), wire.map { it.jsonObject["role"]!!.jsonPrimitive.content })
    }

    @Test
    fun `Responses gets no empty input_text and no empty assistant message`() {
        val responses = OpenAiResponsesModel(HttpClient(MockEngine { respond("") }), config.copy(format = ApiFormat.OPENAI_RESPONSES, model = "gpt-5.2"), "k")
        val items = responses.toInputItems(
            listOf(
                user("u", "hi"),
                // A reply kept only for its reasoning: no format, no text.
                assistant("a", Part.Reasoning("…"), format = null).forModel(),
                Message("e", "c", Role.USER, listOf(Part.Text("")), 0),
                user("v", "and?"),
            ),
        )
        assertEquals(2, items.size)
        val texts = items.flatMap { it["content"]!!.jsonArray.map { p -> p.jsonObject["text"]!!.jsonPrimitive.content } }
        assertEquals(listOf("hi", "and?"), texts)
    }
}
