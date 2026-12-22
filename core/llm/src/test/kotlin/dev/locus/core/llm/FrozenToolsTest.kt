package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.FoundTool
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A tool a server-side search found is sent as it was first sent, whatever happens to its MCP server afterwards
 * (#783, docs/design/tool-discovery.md): offline, removed, its description or schema changed. Other tools follow
 * today's list, and strict mode keeps the found tool's flag and its share of the limits.
 */
class FrozenToolsTest {
    @kotlin.test.BeforeTest
    @kotlin.test.AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private fun json(text: String): JsonObject = LlmJson.parseToJsonElement(text).jsonObject

    private val issueSchema = json("""{"type":"object","properties":{"title":{"type":"string"},"priority":{"type":"integer"}},"required":["title","priority"]}""")
    private val linear = ToolSpec("mcp__linear__create_issue", "Linear: Creates an issue", issueSchema)
    private val github = ToolSpec("mcp__github__search", "GitHub: Searches code", json("""{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]}"""))

    /** find_tools and call_tool take no strict schema (nothing to type), so they never use the strict budget. */
    private val open = json("""{"type":"object"}""")
    private val loaded = listOf(
        ToolSpec("read_file", "Reads a file", json("""{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}""")),
        ToolSpec("find_tools", "Finds tools", open),
        ToolSpec("call_tool", "Calls a tool", open),
    )
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("file an issue")), 0)

    private fun model(client: io.ktor.client.HttpClient = ScriptedServer(listOf(200 to anthropicHi)).client) =
        AnthropicChatModel(client, ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"), "k")

    /** A turn that searches, finds [name] and calls it. */
    private fun searchAndCall(name: String) = anthropicSse(
        """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[],"usage":{"input_tokens":10,"output_tokens":0}}}""",
        """{"type":"content_block_start","index":0,"content_block":{"type":"server_tool_use","id":"srvtoolu_1","name":"tool_search_tool_bm25"}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"query\":\"issue\"}"}}""",
        """{"type":"content_block_stop","index":0}""",
        """{"type":"content_block_start","index":1,"content_block":{"type":"tool_search_tool_result","tool_use_id":"srvtoolu_1","content":{"type":"tool_search_tool_search_result","tool_references":[{"type":"tool_reference","tool_name":"$name"}]}}}""",
        """{"type":"content_block_stop","index":1}""",
        """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_1","name":"$name","input":{}}}""",
        """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"title\":\"Bug\",\"priority\":2}"}}""",
        """{"type":"content_block_stop","index":2}""",
        """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":20}}""",
        """{"type":"message_stop"}""",
    )

    private class Found(val first: JsonObject, val history: List<Message>, val turn: AssistantTurn)

    /** Runs the search turn for [request], and returns the first request's body and the chat after it, as the agent stores it. */
    private suspend fun found(request: ChatRequest): Found {
        val server = ScriptedServer(listOf(200 to searchAndCall(linear.name)))
        val turn = (model(server.client).stream(request).toList().last() as ChatEvent.Completed).turn
        val reply = Message("a", "c", Role.ASSISTANT, turn.toolCalls + listOfNotNull(turn.foundTools), 1, format = ApiFormat.ANTHROPIC_MESSAGES, rawPayload = turn.rawPayload)
        val result = Message("t", "c", Role.TOOL, listOf(Part.ToolResult("toolu_1", linear.name, "created")), 2)
        val next = Message("u2", "c", Role.USER, listOf(Part.Text("and another")), 3)
        return Found(server.json(0), request.messages + reply + result + next, turn)
    }

    private fun JsonObject.tool(name: String): JsonObject = getValue("tools").jsonArray.map { it.jsonObject }.single { (it["name"] as? JsonPrimitive)?.content == name }
    private fun JsonObject.toolNames(): List<String?> = getValue("tools").jsonArray.map { (it.jsonObject["name"] as? JsonPrimitive)?.content }

    @Test
    fun `the found tool is recorded exactly as the request sent it`() = runTest {
        val f = found(ChatRequest("sys", listOf(user), loaded, "key", deferredTools = listOf(linear, github)))
        val sent = f.first.tool(linear.name)
        assertEquals(Part.FoundTools(listOf(FoundTool(linear.name, linear.description, issueSchema, strict = false))), f.turn.foundTools)
        assertEquals(sent["input_schema"], f.turn.foundTools!!.tools.single().inputSchema)
        // Only what a search returned: GitHub's tool wasn't found, so nothing records it.
        assertEquals(listOf(linear.name), f.turn.foundTools!!.tools.map { it.name })
    }

    @Test
    fun `offline, removed or changed, the found tool goes out byte for byte as first sent`() = runTest {
        val f = found(ChatRequest("sys", listOf(user), loaded, "key", deferredTools = listOf(linear, github)))
        val first = f.first.tool(linear.name).toString()
        val changed = linear.copy(description = "Linear: Creates an issue (v2)", inputSchema = json("""{"type":"object","properties":{"title":{"type":"string"}},"required":["title"]}"""))
        listOf(
            listOf(github),
            listOf(changed, github),
        ).forEach { deferred ->
            val body = model().buildBody(ChatRequest("sys", f.history, loaded, "key", deferredTools = deferred))
            assertEquals(first, body.tool(linear.name).toString())
            assertFalse("No longer available" in body.tool(linear.name).toString())
        }
    }

    @Test
    fun `a new tool and the rest follow today's list`() = runTest {
        val f = found(ChatRequest("sys", listOf(user), loaded, "key", deferredTools = listOf(linear, github)))
        val added = ToolSpec("mcp__notion__search", "Notion: Searches", json("""{"type":"object","properties":{"q":{"type":"string"}}}"""))
        val changed = linear.copy(description = "Linear: Creates an issue (v2)")
        val request = ChatRequest("sys", f.history, loaded, "key", deferredTools = listOf(changed, github, added))
        val body = model().buildBody(request)
        assertEquals(f.first.tool(linear.name).toString(), body.tool(linear.name).toString())
        // Without the record, everything but the found tool is the same: today's list.
        val unrecorded = model().buildBody(request.copy(messages = f.history.map { m -> m.copy(parts = m.parts.filterNot { it is Part.FoundTools }) }))
        assertEquals(unrecorded.toolNames(), body.toolNames())
        unrecorded.toolNames().filterNotNull().filter { it != linear.name }.forEach { assertEquals(unrecorded.tool(it).toString(), body.tool(it).toString(), it) }
        assertNotEquals(unrecorded.tool(linear.name).toString(), body.tool(linear.name).toString())
    }

    @Test
    fun `a record found by a later search counts from its earliest record, and a loaded tool wins`() = runTest {
        val f = found(ChatRequest("sys", listOf(user), loaded, "key", deferredTools = listOf(linear, github)))
        val older = FoundTool(linear.name, "the earliest", issueSchema)
        val history = listOf(f.history[0], f.history[1].copy(parts = listOf(Part.FoundTools(listOf(older))) + f.history[1].parts)) + f.history.drop(2)
        val body = model().buildBody(ChatRequest("sys", history, loaded, "key", deferredTools = listOf(github)))
        assertEquals("the earliest", (body.tool(linear.name)["description"] as JsonPrimitive).content)
        // The same name loaded up front: sent as the loaded tool, once.
        val asLoaded = linear.copy(description = "loaded")
        val loadedBody = model().buildBody(ChatRequest("sys", f.history, loaded + asLoaded, "key", deferredTools = listOf(github)))
        assertEquals(1, loadedBody.toolNames().count { it == linear.name })
        assertNull(loadedBody.tool(linear.name)["defer_loading"])
        assertEquals("loaded", (loadedBody.tool(linear.name)["description"] as JsonPrimitive).content)
        // Tool search off (no deferred tools): no deferred tools at all, as before.
        val off = model().buildBody(ChatRequest("sys", f.history, loaded, "key"))
        assertFalse(linear.name in off.toolNames())
    }

    /** 19 strict tools loaded up front: with the found one, the 20 the API allows per request. */
    private val fullLoad = loaded + (1..19).map { i ->
        ToolSpec("t%02d".format(i), "Tool $i", json("""{"type":"object","properties":{"x":{"type":"string"}},"required":["x"]}"""), strict = true)
    }

    @Test
    fun `strict found tools keep their flag and schema, also with the strict budget full and after strict-off`() = runTest {
        val strictLinear = linear.copy(strict = true)
        val f = found(ChatRequest("sys", listOf(user), fullLoad, "key", deferredTools = listOf(strictLinear, github.copy(strict = true))))
        val first = f.first.tool(linear.name)
        assertEquals(JsonPrimitive(true), first["strict"])
        assertEquals(FoundTool(linear.name, linear.description, first["input_schema"] as JsonObject, strict = true), f.turn.foundTools!!.tools.single())
        // The server changed the tool, and a new typed tool sorts before it: today's choice would give the new one the
        // last strict place. The found tool keeps it, unchanged; the new one goes without strict.
        val changed = strictLinear.copy(inputSchema = json("""{"type":"object","properties":{"title":{"type":"string"},"labels":{"type":"array","items":{"type":"string"}}},"required":["title"]}"""))
        val newcomer = ToolSpec("mcp__aaa__count", "AAA: Counts", json("""{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"]}"""), strict = true)
        val request = ChatRequest("sys", f.history, fullLoad, "key", deferredTools = listOf(changed, newcomer, github.copy(strict = true)))
        val body = model().buildBody(request)
        assertEquals(first.toString(), body.tool(linear.name).toString())
        assertNull(body.tool(newcomer.name)["strict"])
        // The loaded tools' choice never changes because of it.
        fullLoad.filter { it.strict }.forEach { assertEquals(JsonPrimitive(true), body.tool(it.name)["strict"], it.name) }
        // Strict-off: the same schema, without the flag.
        val loose = model().buildBody(StrictFallback.loose(request))
        assertEquals(JsonObject(first.filterKeys { it != "strict" }).toString(), loose.tool(linear.name).toString())
        assertFalse("\"strict\":true" in loose.toString())
    }

    @Test
    fun `a found tool that wasn't strict never becomes strict`() {
        val schema = StrictSchema.anthropic(issueSchema)!!
        val frozen = FoundTool(linear.name, linear.description, schema, strict = false)
        val chosen = StrictTools.anthropic(emptyList(), listOf(linear.copy(strict = true)), listOf(frozen))
        assertFalse(linear.name in chosen)
        // Without records the choice is today's.
        assertEquals(StrictTools.anthropic(emptyList(), listOf(linear.copy(strict = true))), StrictTools.anthropic(emptyList(), listOf(linear.copy(strict = true)), emptyList()))
        assertTrue(linear.name in StrictTools.anthropic(emptyList(), listOf(linear.copy(strict = true))))
    }
}
