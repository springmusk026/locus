package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * #804: a chat that used Anthropic's tool search, continued where the request doesn't use it (Bedrock mantle and
 * runtime, Vertex, a gateway, a model without it). The search's `server_tool_use` and `tool_search_tool_result` blocks
 * aren't sent there: the result's `tool_reference` names a deferred tool those requests don't define, which is a 400
 * ("Tool reference '…' not found in available tools", tool search tool docs). The found tool's call and result stay;
 * the stored chat never changes, and Anthropic's API with tool search gets everything again.
 */
class ToolSearchOffHostsTest {
    @BeforeTest
    @AfterTest
    fun forget() = RejectedFields.clear()

    private fun json(text: String): JsonObject = LlmJson.parseToJsonElement(text).jsonObject

    private val linear = ToolSpec("mcp__linear__create_issue", "Linear: Creates an issue", json("""{"type":"object","properties":{"title":{"type":"string"}}}"""))
    private val loaded = listOf(ToolSpec("read_file", "Reads a file", json("""{"type":"object","properties":{"path":{"type":"string"}}}""")))
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("file an issue")), 0)

    private val anthropic = "https://api.anthropic.com"
    private val hosts = listOf(
        "Bedrock mantle" to (AnthropicCloud.Bedrock("us-east-1").baseUrl to "anthropic.claude-opus-5-5"),
        "Bedrock runtime" to (AnthropicCloud.Bedrock("us-east-1").baseUrl to "global.anthropic.claude-opus-5-6"),
        "Vertex" to (AnthropicCloud.Vertex("my-project", "global").baseUrl to "claude-opus-5-6"),
        "gateway" to ("https://gateway.example.com" to "claude-opus-5-5"),
    )

    private fun model(client: io.ktor.client.HttpClient, baseUrl: String = anthropic, id: String = "claude-opus-5-5") =
        AnthropicChatModel(client, ProviderConfig("p", "P", ApiFormat.ANTHROPIC_MESSAGES, baseUrl, id), "fake-key")

    private fun request(messages: List<Message>) = ChatRequest("sys", messages, loaded, deferredTools = listOf(linear))

    private val searchTurn = anthropicSse(
        """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[],"usage":{"input_tokens":10,"output_tokens":0}}}""",
        """{"type":"content_block_start","index":0,"content_block":{"type":"server_tool_use","id":"srvtoolu_1","name":"tool_search_tool_bm25"}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"query\":\"issue\"}"}}""",
        """{"type":"content_block_stop","index":0}""",
        """{"type":"content_block_start","index":1,"content_block":{"type":"tool_search_tool_result","tool_use_id":"srvtoolu_1","content":{"type":"tool_search_tool_search_result","tool_references":[{"type":"tool_reference","tool_name":"${linear.name}"}]}}}""",
        """{"type":"content_block_stop","index":1}""",
        """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_1","name":"${linear.name}","input":{}}}""",
        """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"title\":\"Bug\"}"}}""",
        """{"type":"content_block_stop","index":2}""",
        """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":20}}""",
        """{"type":"message_stop"}""",
    )

    /** The chat after a turn on Anthropic's API that searched, found the Linear tool and called it; then [after]. */
    private suspend fun searched(vararg after: Message): List<Message> {
        val server = ScriptedServer(listOf(200 to searchTurn))
        val turn = (model(server.client).stream(request(listOf(user))).toList().last() as ChatEvent.Completed).turn
        assertTrue("tool_search_tool_bm25" in server.body(0), "the first request used tool search")
        val reply = Message("a", "c", Role.ASSISTANT, turn.toolCalls + listOfNotNull(turn.foundTools), 1, format = ApiFormat.ANTHROPIC_MESSAGES, rawPayload = turn.rawPayload)
        val result = Message("t", "c", Role.TOOL, listOf(Part.ToolResult("toolu_1", linear.name, "created")), 2)
        val next = Message("u2", "c", Role.USER, listOf(Part.Text("and another")), 3)
        return listOf(user, reply, result) + after + next
    }

    private fun JsonObject.messages(): List<JsonObject> = getValue("messages").jsonArray.map { it.jsonObject }
    private fun JsonObject.types(): List<String?> = getValue("content").jsonArray.map { (it.jsonObject["type"] as? JsonPrimitive)?.content }
    private fun JsonObject.role(): String = (getValue("role") as JsonPrimitive).content

    @Test
    fun `moved to Bedrock, Vertex or a gateway the search blocks stay home and the found tool's call goes`() = runTest {
        val history = searched()
        val stored = history.map { it.rawPayload }
        for ((name, host) in hosts) {
            val server = ScriptedServer(listOf(200 to anthropicHi))
            model(server.client, host.first, host.second).stream(request(history)).toList()
            val body = server.json(0)
            val sent = server.body(0)
            assertFalse("tool_search_tool" in sent, "$name: $sent")
            assertFalse("tool_reference" in sent, name)
            assertFalse("server_tool_use" in sent, name)
            val messages = body.messages()
            assertEquals(listOf("user", "assistant", "user"), messages.map { it.role() }, name)
            assertEquals(listOf("tool_use"), messages[1].types(), name)
            assertEquals("toolu_1", (messages[1].getValue("content").jsonArray[0].jsonObject["id"] as JsonPrimitive).content)
            assertEquals("tool_result", messages[2].types().first(), name)
        }
        assertEquals(stored, history.map { it.rawPayload })
    }

    @Test
    fun `back on Anthropic's API with tool search, everything is sent as before`() = runTest {
        val history = searched()
        val before = model(ScriptedServer(emptyList()).client).buildBody(request(history))
        for ((_, host) in hosts) model(ScriptedServer(emptyList()).client, host.first, host.second).buildBody(request(history))
        val server = ScriptedServer(listOf(200 to anthropicHi))
        model(server.client).stream(request(history)).toList()
        assertEquals(before, server.json(0))
        val assistant = server.json(0).messages()[1]
        assertEquals(listOf("server_tool_use", "tool_search_tool_result", "tool_use"), assistant.types())
        // The blocks go as stored, byte for byte (the last message's cache breakpoint is elsewhere).
        assertEquals(LlmJson.parseToJsonElement(history[1].rawPayload!!), assistant.getValue("content"))
    }

    @Test
    fun `on Anthropic's API without tool search for the request, the blocks stay home too`() = runTest {
        val history = searched()
        // A model the tool search docs don't list, and a request with no deferred tools.
        val older = model(ScriptedServer(emptyList()).client, anthropic, "claude-opus-4-1").buildBody(request(history))
        val none = model(ScriptedServer(emptyList()).client).buildBody(ChatRequest("sys", history, loaded))
        for (body in listOf(older, none)) {
            assertFalse("tool_search_tool" in body.toString())
            assertEquals(listOf("tool_use"), body.messages()[1].types())
        }
    }

    @Test
    fun `a turn that only searched sends no empty message`() = runTest {
        val onlySearch = Message(
            "a0", "c", Role.ASSISTANT, emptyList(), 1, format = ApiFormat.ANTHROPIC_MESSAGES,
            rawPayload = """[{"type":"server_tool_use","id":"srvtoolu_9","name":"tool_search_tool_regex","input":{"query":"x"}},""" +
                """{"type":"tool_search_tool_result","tool_use_id":"srvtoolu_9","content":{"type":"tool_search_tool_search_result","tool_references":[]}}]""",
        )
        val history = listOf(user, onlySearch, Message("u2", "c", Role.USER, listOf(Part.Text("go on")), 2))
        for ((name, host) in hosts) {
            val body = model(ScriptedServer(emptyList()).client, host.first, host.second).buildBody(request(history))
            val messages = body.messages()
            assertEquals(listOf("user"), messages.map { it.role() }, name)
            assertEquals(listOf("text", "text"), messages[0].types(), name)
        }
    }

    @Test
    fun `only tool search blocks go, and a chat without any sends the same list`() {
        val other = """[{"type":"server_tool_use","id":"srvtoolu_w","name":"web_search","input":{"query":"x"}},""" +
            """{"type":"web_search_tool_result","tool_use_id":"srvtoolu_w","content":[]},""" +
            """{"type":"server_tool_use","id":"srvtoolu_r","name":"tool_search_tool_regex","input":{"query":"x"}},""" +
            """{"type":"server_tool_use","id":"srvtoolu_n","name":"renamed_search","input":{}},""" +
            """{"type":"tool_search_tool_result","tool_use_id":"srvtoolu_n","content":{"type":"tool_search_tool_search_result","tool_references":[]}},""" +
            """{"type":"text","text":"ok"}]"""
        val m = Message("a", "c", Role.ASSISTANT, emptyList(), 1, format = ApiFormat.ANTHROPIC_MESSAGES, rawPayload = other)
        val kept = LlmJson.parseToJsonElement(AnthropicHistory.forWire(listOf(m), 0, dropFallback = true, dropToolSearch = true).single().rawPayload!!) as JsonArray
        assertEquals(listOf("server_tool_use", "web_search_tool_result", "text"), kept.map { (it.jsonObject["type"] as JsonPrimitive).content })
        assertEquals("srvtoolu_w", (kept[0].jsonObject["id"] as JsonPrimitive).content)

        val plain = listOf(user, Message("a", "c", Role.ASSISTANT, emptyList(), 1, format = ApiFormat.ANTHROPIC_MESSAGES, rawPayload = """[{"type":"text","text":"hi"}]"""))
        assertSame(plain, AnthropicHistory.forWire(plain, 0, dropFallback = true, dropToolSearch = true))
        // Kept on request, as Anthropic's API with tool search needs them.
        assertEquals(other, AnthropicHistory.forWire(listOf(m), 0, dropFallback = false, dropToolSearch = false).single().rawPayload)
    }

    // ---- Thinking made after the search no longer matches its prefix (ThinkingBinding) ----------------

    private val mismatch = anthropic400("messages.3.content.0: Invalid `signature` in `thinking` block. The block is bound to a different conversation.")
    private val thought = Message(
        "a2", "c", Role.ASSISTANT, listOf(Part.Text("Filed.")), 3, format = ApiFormat.ANTHROPIC_MESSAGES,
        rawPayload = """[{"type":"thinking","thinking":"done","signature":"sig-after-search"},{"type":"text","text":"Filed."}]""",
    )
    private fun JsonObject.thinkingBlocks(): Int = messages().sumOf { m -> m.types().count { it == "thinking" } }
    private fun JsonObject.binding(): Boolean = (this["thinking"] as? JsonObject)?.containsKey("block_binding") == true

    @Test
    fun `on Bedrock a mismatch climbs to the setting, then to no thinking when the setting is refused`() = runTest {
        val history = searched(thought)
        for (id in listOf("anthropic.claude-opus-5-5", "global.anthropic.claude-opus-5-6")) {
            val server = ScriptedServer(listOf(mismatch, anthropic400("thinking: Extra inputs are not permitted"), 200 to anthropicHi))
            val turn = (model(server.client, AnthropicCloud.Bedrock("us-east-1").baseUrl, id).stream(request(history)).toList().last() as ChatEvent.Completed).turn
            assertEquals(3, server.requests.size, id)
            assertEquals(1, server.json(0).thinkingBlocks())
            assertFalse(server.json(0).binding())
            assertTrue(server.json(1).binding(), id)
            assertEquals(ThinkingBinding.BETA, server.betas(1).last())
            assertEquals(0, server.json(2).thinkingBlocks(), id)
            (0..2).forEach { assertFalse("tool_search_tool" in server.body(it), id) }
            assertEquals(Part.ThinkingDropped(id, byHand = true), turn.thinkingDropped)
        }
        assertEquals("""[{"type":"thinking","thinking":"done","signature":"sig-after-search"},{"type":"text","text":"Filed."}]""", history[3].rawPayload)
    }

    @Test
    fun `on Vertex the drop-block setting is enough when it gets through`() = runTest {
        val history = searched(thought)
        val server = ScriptedServer(listOf(mismatch, 200 to anthropicHi))
        val vertex = AnthropicCloud.Vertex("my-project", "global").baseUrl
        val turn = (model(server.client, vertex, "claude-opus-5-6").stream(request(history)).toList().last() as ChatEvent.Completed).turn
        assertEquals(2, server.requests.size)
        assertTrue(server.json(1).binding())
        assertEquals(1, server.json(1).thinkingBlocks())
        assertEquals(Part.ThinkingDropped("claude-opus-5-6"), turn.thinkingDropped)
    }
}
