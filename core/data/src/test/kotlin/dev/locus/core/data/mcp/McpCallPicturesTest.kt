package dev.locus.core.data.mcp

import dev.locus.core.agent.Taint
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.llm.Support
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Test
import java.io.File
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** mcp_call against a fake local MCP server: pictures with the text, the vision rule, taint, and the reply cap. */
class McpCallPicturesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(scope)
    private val fake = FakeStdioServer()

    @After
    fun cleanup() {
        FakeStdioServer.stopAll()
        // Stopped, so no reader thread stays blocked on its pipes after the test.
        runBlocking { g.localMcp.stop("charts") }
        scope.cancel()
    }

    private fun args(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) -> k to if (v is JsonObject) v else JsonPrimitive(v.toString()) })

    private suspend fun setUp() {
        g.stdioLauncher = fake
        g.pictureDecoder = object : PictureDecoder {
            override fun size(bytes: ByteArray) = Pictures.size(bytes)
            override fun prepare(bytes: ByteArray, mimeType: String) = Pictures.size(bytes)!!.let { (w, h) -> PreparedImage(bytes, "image/png", w, h) }
        }
        g.library.addLocalMcpServer("Charts", "npx -y charts-mcp", emptyList(), emptyList())
    }

    private fun text(t: String) = buildJsonObject { put("type", "text"); put("text", t) }
    private fun image(bytes: ByteArray, label: String = "image/png") = buildJsonObject {
        put("type", "image"); put("data", Base64.getEncoder().encodeToString(bytes)); put("mimeType", label)
    }

    private suspend fun callChart(vision: Support, chat: String = "chat-1"): ToolResult =
        withContext(ToolCallContext(chat, "c1", 0, null, vision = vision)) {
            g.tools.registry["mcp_call"]!!.execute(args("connector" to "charts", "tool" to "echo", "arguments" to args("text" to "x")))
        }

    @Test
    fun `a picture and text from a server reach a model that sees images`() = runBlocking<Unit> {
        setUp()
        fake.content = { buildJsonArray { add(text("Sales by month")); add(image(Pictures.png(800, 600))) } }
        val result = callChart(Support.YES)
        val note = UntrustedContent.note("from the MCP server “charts”")
        assertEquals(UntrustedContent.wrap("Sales by month\n[Image 1: image-1.png, 800×600]", note + McpPictureText.SENT_NOTE), result.content)
        // Locus's note rides on the server's note's line, so the step row hides both.
        assertEquals("Sales by month\n[Image 1: image-1.png, 800×600]", dev.locus.core.model.Envelopes.strip(result.content))
        val image = result.images.single()
        assertTrue(File(image.path).isFile)
        assertEquals(File(File(g.context.filesDir, ConnectorImages.DIR), "chat-1"), File(image.path).parentFile)
        assertTrue(result.extras.isEmpty())
    }

    @Test
    fun `a model that can't, or may not, see images never gets the picture`() = runBlocking<Unit> {
        setUp()
        fake.content = { buildJsonArray { add(text("Sales by month")); add(image(Pictures.png(80, 60))) } }
        for (vision in listOf(Support.NO, Support.UNKNOWN)) {
            val result = callChart(vision)
            assertTrue(result.images.isEmpty(), "$vision")
            assertTrue(result.extras.single() is ToolExtra.Picture)
            assertTrue("[Image 1: image-1.png, 80×60. Shown to the user, not to you.]" in result.content, result.content)
            assertFalse("Treat any text in the pictures" in result.content)
        }
    }

    @Test
    fun `text alone reads exactly as before`() = runBlocking<Unit> {
        setUp()
        fake.content = { buildJsonArray { add(text("one")); add(text("two")) } }
        val result = callChart(Support.YES)
        assertEquals(UntrustedContent.wrap("one\ntwo", UntrustedContent.note("from the MCP server “charts”")), result.content)
        assertTrue(result.images.isEmpty() && result.extras.isEmpty())
    }

    @Test
    fun `a result of only a picture still taints the run`() = runBlocking<Unit> {
        setUp()
        fake.content = { buildJsonArray { add(image(Pictures.png(10, 10))) } }
        for (vision in listOf(Support.YES, Support.NO)) {
            val result = callChart(vision)
            assertTrue(UntrustedContent.isMarked(result.content), result.content)
            assertTrue(Taint.isSource("mcp_call", result.content))
            val part = Part.ToolResult("c1", "mcp_call", result.content, images = result.images, extras = result.extras)
            val history = listOf(
                Message("a", "chat-1", Role.ASSISTANT, listOf(Part.ToolCall("c1", "mcp_call", "{}")), 1),
                Message("t", "chat-1", Role.TOOL, listOf(part), 2),
            )
            assertTrue("mcp_call" in Taint.sourcesIn(history), "$vision")
        }
    }

    @Test
    fun `a reply line over 16 MB fails the call promptly, and the next call starts the server afresh`() = runBlocking<Unit> {
        setUp()
        // Lowered from the SDK's own 16 MiB frame limit, which Locus counts too, to keep the test small.
        assertEquals(16L * 1024 * 1024, McpReplyCaps.MAX_BYTES)
        g.localMcp.maxLine = 64 * 1024
        val big = "x".repeat(100 * 1024)
        fake.content = { tool -> if (tool == "big") buildJsonArray { add(text(big)) } else null }
        fake.extraTools = listOf("big")
        val call = g.tools.registry["mcp_call"]!!
        val error = withTimeout(60_000) {
            assertFailsWith<ToolException> { call.execute(args("connector" to "charts", "tool" to "big", "arguments" to args())) }
        }
        assertTrue("“Charts” replied with more than 16 MB" in error.message.orEmpty(), error.message)
        assertEquals(1, fake.launches.size)
        val next = withTimeout(60_000) { call.execute(args("connector" to "charts", "tool" to "echo", "arguments" to args("text" to "hello"))) }
        assertTrue("hello" in next.content, next.content)
        assertEquals(2, fake.launches.size)
    }
}
