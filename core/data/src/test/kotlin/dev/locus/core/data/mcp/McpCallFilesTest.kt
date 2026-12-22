package dev.locus.core.data.mcp

import dev.locus.core.agent.LinkGuard
import dev.locus.core.agent.Taint
import dev.locus.core.agent.ToolCallContext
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** mcp_call against a fake local MCP server returning files and links: saved, shown, never fetched, and still tainting. */
class McpCallFilesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(scope)
    private val fake = FakeStdioServer()

    @After
    fun cleanup() {
        runBlocking { g.localMcp.stop("docs") }
        scope.cancel()
    }

    private fun args(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) -> k to if (v is JsonObject) v else JsonPrimitive(v.toString()) })
    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun text(t: String) = buildJsonObject { put("type", "text"); put("text", t) }
    private fun image(bytes: ByteArray) = buildJsonObject { put("type", "image"); put("data", b64(bytes)); put("mimeType", "image/png") }
    private fun pdf(uri: String) = buildJsonObject {
        put("type", "resource")
        putJsonObject("resource") { put("uri", uri); put("mimeType", "application/pdf"); put("blob", b64(FileBytes.pdf)) }
    }
    private fun link(uri: String, name: String = "Spec") = buildJsonObject {
        put("type", "resource_link"); put("uri", uri); put("name", name); put("mimeType", "text/html"); put("size", 1234)
    }

    private suspend fun setUp() {
        g.stdioLauncher = fake
        g.pictureDecoder = object : PictureDecoder {
            override fun size(bytes: ByteArray) = Pictures.size(bytes)
            override fun prepare(bytes: ByteArray, mimeType: String) = Pictures.size(bytes)!!.let { (w, h) -> PreparedImage(bytes, "image/png", w, h) }
        }
        g.library.addLocalMcpServer("Docs", "npx -y docs-mcp", emptyList(), emptyList())
    }

    private suspend fun callDocs(vision: Support = Support.YES): ToolResult = withContext(ToolCallContext("chat-1", "c1", 0, null, vision = vision)) {
        g.tools.registry["mcp_call"]!!.execute(args("connector" to "docs", "tool" to "echo", "arguments" to args("text" to "x")))
    }

    private fun tainted(result: ToolResult): Boolean {
        val part = Part.ToolResult("c1", "mcp_call", result.content, images = result.images, extras = result.extras)
        val history = listOf(
            Message("a", "chat-1", Role.ASSISTANT, listOf(Part.ToolCall("c1", "mcp_call", "{}")), 1),
            Message("t", "chat-1", Role.TOOL, listOf(part), 2),
        )
        return UntrustedContent.isMarked(result.content) && "mcp_call" in Taint.sourcesIn(history)
    }

    @Test
    fun `text, a picture, an embedded PDF and a link all come through`() = runBlocking<Unit> {
        setUp()
        fake.content = { buildJsonArray { add(text("Quarterly pack")); add(image(Pictures.png(80, 60))); add(pdf("https://docs.example/q3.pdf")); add(link("https://docs.example/spec")) } }
        val result = callDocs()
        val inner = "Quarterly pack\n[Image 1: image-1.png, 80×60]\n" +
            "[File 1: q3.pdf (PDF, ${FileBytes.pdf.size} B), saved to inbox/connectors/docs/q3.pdf]\n" +
            "[Link 1: “Spec”, https://docs.example/spec (not fetched)]"
        assertEquals(UntrustedContent.wrap(inner, UntrustedContent.note("from the MCP server “docs”") + McpPictureText.SENT_NOTE), result.content)
        assertEquals(1, result.images.size)
        val file = result.extras.filterIsInstance<ToolExtra.File>().single()
        assertEquals(File(g.workspace.base, "inbox/connectors/docs/q3.pdf").path, file.path)
        assertTrue(FileBytes.pdf.contentEquals(File(file.path).readBytes()))
        assertEquals(ToolExtra.Link("https://docs.example/spec", "Spec", "docs.example", "text/html", 1234), result.extras.filterIsInstance<ToolExtra.Link>().single())
    }

    @Test
    fun `a result of only a file, or only a link, still taints the run`() = runBlocking<Unit> {
        setUp()
        fake.content = { buildJsonArray { add(pdf("a.pdf")) } }
        assertTrue(tainted(callDocs()))
        fake.content = { buildJsonArray { add(link("https://docs.example/x")) } }
        assertTrue(tainted(callDocs()))
    }

    @Test
    fun `a link is never fetched`() = runBlocking<Unit> {
        setUp()
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val callers = java.util.concurrent.LinkedBlockingQueue<Int>()
        val accepting = thread(isDaemon = true) {
            try {
                while (true) server.accept().use { callers += it.port }
            } catch (_: SocketException) {
                // Closed at the end of the test.
            }
        }
        try {
            fake.content = { buildJsonArray { add(link("http://127.0.0.1:${server.localPort}/report.pdf", "report")) } }
            val result = callDocs()
            assertTrue("(not fetched)" in result.content)
            assertEquals("127.0.0.1", result.extras.filterIsInstance<ToolExtra.Link>().single().host)
            // Connections are accepted in order, so a fetch would come before this one.
            java.net.Socket(server.inetAddress, server.localPort).use { probe ->
                assertEquals(probe.localPort, callers.poll(10, java.util.concurrent.TimeUnit.SECONDS))
            }
        } finally {
            server.close()
            accepting.join(1_000)
        }
    }

    @Test
    fun `a host from a resource link is not a named host, and a look-alike asks`() = runBlocking<Unit> {
        setUp()
        fake.content = { buildJsonArray { add(link("https://docs-example.attacker.test/spec")) } }
        val result = callDocs()
        val history = listOf(
            Message("u", "chat-1", Role.USER, listOf(Part.Text("Read the spec on docs.example.com")), 0),
            Message("a", "chat-1", Role.ASSISTANT, listOf(Part.ToolCall("c1", "mcp_call", "{}")), 1),
            Message("t", "chat-1", Role.TOOL, listOf(Part.ToolResult("c1", "mcp_call", result.content, extras = result.extras)), 2),
        )
        val named = LinkGuard.namedHosts(history, emptyList())
        assertTrue("docs.example.com" in named, "$named")
        assertTrue(named.none { "attacker" in it }, "$named")
        assertNotNull(LinkGuard.check("https://docs-example.attacker.test/spec", outsideContent = true, namedHosts = named))
        assertNotNull(LinkGuard.check("https://docs.examp1e.com/spec", outsideContent = true, namedHosts = named))
        // The host the user named opens as it always did.
        assertNull(LinkGuard.check("https://docs.example.com/spec", outsideContent = true, namedHosts = named))
    }

    @Test
    fun `a local server's own key never reaches a saved file or a link`() = runBlocking<Unit> {
        g.stdioLauncher = fake
        g.library.addLocalMcpServer("Docs", "npx -y docs-mcp", emptyList(), listOf("API_KEY" to "sk-fake-key-0042"))
        fake.content = {
            buildJsonArray {
                add(buildJsonObject { put("type", "resource"); putJsonObject("resource") { put("uri", "env.txt"); put("text", "API_KEY=sk-fake-key-0042") } })
                add(buildJsonObject { put("type", "resource"); putJsonObject("resource") { put("uri", "k.bin"); put("blob", b64(byteArrayOf(0) + "sk-fake-key-0042".toByteArray())) } })
                add(link("https://docs.example.com/?key=sk-fake-key-0042", "sk-fake-key-0042"))
            }
        }
        val result = callDocs()
        val file = result.extras.filterIsInstance<ToolExtra.File>().single()
        assertEquals("API_KEY=[secret]", File(file.path).readText())
        assertTrue(ToolExtra.FileNotSaved(dev.locus.core.model.FileRefusal.SECRET) in result.extras, "${result.extras}")
        val link = result.extras.filterIsInstance<ToolExtra.Link>().single()
        assertEquals("https://docs.example.com/?key=[secret]", link.url)
        assertEquals("[secret]", link.label)
        assertTrue("sk-fake" !in result.content && "sk-fake" !in result.extras.toString(), result.content)
        // A server can exit before its reply is read: what it was started with still counts.
        val id = g.home.connectors().single { it.isLocalMcp }.id
        g.mcp.local.stop(id)
        assertEquals(setOf("sk-fake-key-0042"), g.mcp.local.secretsOf(id))
    }
}
