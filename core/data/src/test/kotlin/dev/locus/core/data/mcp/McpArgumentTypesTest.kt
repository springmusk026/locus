package dev.locus.core.data.mcp

import dev.locus.core.agent.ToolDiscovery
import dev.locus.core.llm.LlmJson
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Part
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The owner's report end to end: a model sends `{"limit": "5"}` to an MCP tool whose schema says integer
 * (`Optional[int]`, as Python servers write it). It goes through call_tool, ToolRegistry.resolve and
 * mcp_call's precheck, and the server receives 5; what can't be converted is refused with the fix first.
 */
class McpArgumentTypesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(
        scope,
        AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false),
    )
    private val fake = FakeStdioServer().apply {
        extraTools = listOf("search")
        reshape = { tools ->
            tools.map { t ->
                if (t["name"].toString() != "\"search\"") t else buildJsonObject {
                    t.forEach { (k, v) -> if (k != "inputSchema") put(k, v) }
                    putJsonObject("inputSchema") {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("text") { put("type", "string") }
                            putJsonObject("limit") {
                                putJsonArray("anyOf") {
                                    add(buildJsonObject { put("type", "integer") })
                                    add(buildJsonObject { put("type", "null") })
                                }
                            }
                        }
                        putJsonArray("required") { add(kotlinx.serialization.json.JsonPrimitive("text")) }
                    }
                }
            }
        }
    }

    @After
    fun cleanup() {
        scope.cancel()
        FakeStdioServer.stopAll()
    }

    private val registry by lazy { g.tools.registry.deferring(ToolDiscovery.CORE_V2, McpDiscovery(g.mcp, g.home), strict = true) }

    private fun callTool(arguments: String) = Part.ToolCall("c1", "call_tool", """{"name":"mcp__files__search","arguments":$arguments}""")

    @Test
    fun `a quoted integer reaches the server as an integer, with a note`() = runBlocking<Unit> {
        g.stdioLauncher = fake
        g.library.addLocalMcpServer("Files", "npx -y server", emptyList(), emptyList())
        val resolved = registry.resolve(callTool("""{"text":"hi","limit":"5"}"""))
        assertEquals("mcp_call", resolved.call.name)
        val mcpCall = registry["mcp_call"]!!
        val args = LlmJson.parseToJsonElement(resolved.call.argumentsJson).jsonObject
        val coerced = mcpCall.coerce(args)
        assertEquals("""{"text":"hi","limit":5}""", (coerced.value as JsonObject)["arguments"].toString())
        assertEquals("[Locus: sent limit as 5 (integer), not \"5\". Send integers without quotes.]", coerced.note())
        assertNull(mcpCall.precheck(coerced.value as JsonObject))
        mcpCall.execute(coerced.value as JsonObject)
        val sent = fake.received.map { LlmJson.parseToJsonElement(it).jsonObject }.last { it["method"].toString() == "\"tools/call\"" }
        assertEquals("""{"text":"hi","limit":5}""", sent["params"]!!.jsonObject["arguments"].toString())
    }

    @Test
    fun `what can't be converted is refused with the fix first`() = runBlocking<Unit> {
        g.stdioLauncher = fake
        g.library.addLocalMcpServer("Files", "npx -y server", emptyList(), emptyList())
        val resolved = registry.resolve(callTool("""{"limit":"5.5"}"""))
        val mcpCall = registry["mcp_call"]!!
        val args = LlmJson.parseToJsonElement(resolved.call.argumentsJson).jsonObject
        val coerced = mcpCall.coerce(args)
        assertTrue(!coerced.changed)
        val refusal = mcpCall.precheck(coerced.value as JsonObject)!!
        assertTrue(refusal.startsWith("Not called: the arguments don't fit search's schema.\n"), refusal)
        assertTrue("- arguments.text: missing, and it's required (string)" in refusal, refusal)
        assertTrue("- arguments.limit: expected integer or null, got string \"5.5\". Send a whole number without quotes" in refusal, refusal)
        assertTrue("Call again with only these fixed." in refusal, refusal)
    }

    @Test
    fun `arguments sent as a JSON string are read as the object`() = runBlocking<Unit> {
        g.stdioLauncher = fake
        g.library.addLocalMcpServer("Files", "npx -y server", emptyList(), emptyList())
        val mcpCall = registry["mcp_call"]!!
        val args = LlmJson.parseToJsonElement("""{"connector":"files","tool":"search","arguments":"{\"text\":\"hi\",\"limit\":\"2\"}"}""").jsonObject
        val coerced = mcpCall.coerce(args)
        assertEquals("""{"text":"hi","limit":2}""", (coerced.value as JsonObject)["arguments"].toString())
        assertEquals(listOf("arguments", "limit"), coerced.changes.map { it.field })
    }
    @Test
    fun `remote servers are listed before the first request, once per process, local ones never`() = runBlocking<Unit> {
        val listed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val discovery = McpDiscovery(
            tools = { id -> listed += id; emptyList() },
            trusted = { false },
            servers = { listOf(McpDiscovery.Server("remote", "Remote"), McpDiscovery.Server("local", "Local")) },
            alreadyListed = { null },
            warmable = { it == "remote" },
        )
        discovery.warm()
        discovery.warm()
        assertEquals(listOf("remote"), listed)
    }

    @Test
    fun `the warm-up waits at most its cap, and a later run doesn't wait again for a slow server`() = runBlocking<Unit> {
        val discovery = McpDiscovery(
            tools = { kotlinx.coroutines.delay(30_000); emptyList() },
            trusted = { false },
            servers = { listOf(McpDiscovery.Server("slow", "Slow")) },
            alreadyListed = { null },
            warmable = { true },
        )
        val first = kotlin.system.measureTimeMillis { discovery.warm() }
        assertTrue(first in McpDiscovery.WARM_WAIT_MS..McpDiscovery.WARM_WAIT_MS + 1_000, "$first ms")
        val second = kotlin.system.measureTimeMillis { discovery.warm() }
        assertTrue(second < 200, "$second ms")
    }
}
