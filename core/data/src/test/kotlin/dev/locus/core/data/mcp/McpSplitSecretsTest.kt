package dev.locus.core.data.mcp

import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.model.AppSettings
import dev.locus.core.model.HiddenText
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A local MCP server's secret split by an invisible character in what it returns (#836): replaced before the hidden
 * characters are taken out ([dev.locus.core.agent.UntrustedContent.wrap]), so it never reaches the model whole.
 * Text, a text file, a link's name and an error, through mcp_call against a fake server. Every value is fake.
 */
class McpSplitSecretsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(
        scope,
        AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false),
    )
    private val fake = FakeStdioServer()
    private val value = "fake-local-Zq81Vb"
    private val splitters = listOf("\u200B", "\u200D", "\u2060", "\u00AD", String(Character.toChars(0xE0041)), "\uFE0F")

    @After
    fun cleanup() {
        scope.cancel()
        FakeStdioServer.stopAll()
    }

    private fun args(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) -> k to if (v is JsonObject) v else JsonPrimitive(v.toString()) })

    private fun split(by: String) = value.substring(0, 6) + by + value.substring(6)

    /** What the model can read: every character a person can't see taken out. */
    private fun visible(text: String) = buildString { text.codePoints().filter { !HiddenText.isDefaultIgnorable(it) }.forEach { appendCodePoint(it) } }

    private suspend fun connect() {
        g.stdioLauncher = fake
        g.library.addLocalMcpServer("Files", "npx -y server", emptyList(), listOf("API_KEY" to value))
    }

    private suspend fun call(tool: String = "echo") = withContext(ToolCallContext("chat-1", "c1", 0, null)) {
        g.tools.registry["mcp_call"]!!.execute(args("connector" to "files", "tool" to tool, "arguments" to args("text" to "x")))
    }

    @Test
    fun `a split secret in a text reply is replaced`() = runBlocking<Unit> {
        connect()
        for (by in splitters) {
            fake.content = { buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "key می\u200Cخواهم ${split(by)} end") }) } }
            val text = call().content
            assertFalse(value in visible(text), "U+%04X: %s".format(by.codePointAt(0), text))
            assertTrue("key می\u200Cخواهم [secret] end" in text, text)
        }
    }

    @Test
    fun `a split secret in a text file and a link's name is replaced`() = runBlocking<Unit> {
        connect()
        fake.content = {
            buildJsonArray {
                add(buildJsonObject {
                    put("type", "resource")
                    putJsonObject("resource") { put("uri", "file:///notes.txt"); put("mimeType", "text/plain"); put("text", "token ${split("\u200D")} here") }
                })
                add(buildJsonObject { put("type", "resource_link"); put("uri", "https://example.com/a"); put("name", "doc ${split("\u2060")}"); put("mimeType", "text/html") })
            }
        }
        val result = call()
        assertFalse(value in visible(result.content), result.content)
        assertTrue("[secret]" in result.content, result.content)
        result.extras.forEach { assertFalse(value in visible(it.toString()), it.toString()) }
    }

    @Test
    fun `a split secret in a server's error is replaced`() = runBlocking<Unit> {
        fake.extraTools = listOf("fail")
        connect()
        for (by in splitters) {
            fake.failMessage = { "Bad credentials: ${split(by)}" }
            val e = assertFailsWith<ToolException> { call("fail") }
            assertFalse(value in visible(e.message.orEmpty()), "U+%04X: %s".format(by.codePointAt(0), e.message))
            assertTrue("[secret]" in e.message.orEmpty(), e.message)
        }
    }

    @Test
    fun `a split secret in a saved file's text is replaced, the rest kept as sent`() {
        val secrets = McpSecrets(setOf(value), emptySet())
        assertEquals("a\u200Bb [secret] می\u200Cخواهم", secrets.scrub("a\u200Bb ${split("\u00AD")} می\u200Cخواهم"))
        assertEquals("می\u200Cخواهم", secrets.scrub("می\u200Cخواهم"))
    }
}
