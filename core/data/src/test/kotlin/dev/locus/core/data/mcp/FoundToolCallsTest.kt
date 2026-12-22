package dev.locus.core.data.mcp

import dev.locus.core.agent.ToolDiscovery
import dev.locus.core.agent.ToolException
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
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A tool a server-side search found keeps its first definition in the chat's requests (core/llm `FrozenTools`, #782),
 * so the model can call it after its server changed. Such a call goes through `ToolRegistry.resolve` to mcp_call,
 * which refuses it locally, before anyone is asked and without reaching the server, when the connector was removed,
 * the server no longer lists the tool, or the tool changed.
 */
class FoundToolCallsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(
        scope,
        AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false),
    )
    private val fake = FakeStdioServer().apply { extraTools = listOf("search") }

    @After
    fun cleanup() {
        scope.cancel()
        FakeStdioServer.stopAll()
    }

    private val registry by lazy { g.tools.registry.deferring(ToolDiscovery.CORE_V2, McpDiscovery(g.mcp, g.home), strict = true) }

    /** The model calls the found tool by its own name, as after Anthropic's tool search. */
    private val call = Part.ToolCall("toolu_1", "mcp__files__search", """{"text":"hi"}""")

    private fun calls() = fake.received.count { "\"tools/call\"" in it }

    /** Connects the server and checks the call goes through while nothing changed; returns mcp_call's arguments. */
    private suspend fun connected(): JsonObject {
        g.stdioLauncher = fake
        g.library.addLocalMcpServer("Files", "npx -y server", emptyList(), emptyList())
        val resolved = registry.resolve(call)
        assertEquals("mcp_call", resolved.call.name)
        val args = LlmJson.parseToJsonElement(resolved.call.argumentsJson).jsonObject
        assertNull(registry["mcp_call"]!!.precheck(args))
        return args
    }

    @Test
    fun `a removed connector is refused locally`() = runBlocking<Unit> {
        val args = connected()
        g.library.removeConnector("files")
        val args2 = LlmJson.parseToJsonElement(registry.resolve(call).call.argumentsJson).jsonObject
        assertEquals(args, args2)
        val refusal = assertNotNull(registry["mcp_call"]!!.precheck(args2))
        assertTrue("files" in refusal && "wasn't called" in refusal, refusal)
        assertFailsWith<ToolException> { registry["mcp_call"]!!.execute(args2) }
        assertEquals(0, calls())
    }

    @Test
    fun `a tool the server no longer lists is refused locally`() = runBlocking<Unit> {
        val args = connected()
        fake.extraTools = emptyList()
        assertTrue(g.library.checkTools("files"))
        val refusal = assertNotNull(registry["mcp_call"]!!.precheck(args))
        assertTrue("search" in refusal && "wasn't called" in refusal, refusal)
        assertEquals(0, calls())
    }

    @Test
    fun `a tool the server added since it was last listed isn't refused as gone`() = runBlocking<Unit> {
        connected()
        fake.extraTools = listOf("search", "extra")
        val args = LlmJson.parseToJsonElement("""{"connector":"files","tool":"extra","arguments":{"text":"hi"}}""").jsonObject
        val refusal = registry["mcp_call"]!!.precheck(args)
        assertTrue(refusal == null || "doesn't offer" !in refusal, refusal)
    }

    @Test
    fun `arguments for the schema the chat found, after the server changed it, are refused locally`() = runBlocking<Unit> {
        val args = connected()
        fake.properties = listOf("query")
        assertTrue(g.library.checkTools("files"))
        val refusal = assertNotNull(registry["mcp_call"]!!.precheck(args))
        assertTrue("wasn't called" in refusal, refusal)
        assertEquals(0, calls())
    }
}
