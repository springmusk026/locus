package dev.locus.core.data.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.home.Connector
import dev.locus.core.testing.TestGraph
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A remote MCP server's reply is capped at 24 MB, per event for an event stream, and the next call still works. */
class McpReplyCapsTest {
    private val servers = mutableListOf<HttpServer>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() {
        servers.forEach { it.stop(0) }
        scope.cancel()
    }

    /** Lowered from 16 MB so the tests stay small; the real cap is checked on its own. */
    private val cap = 512L * 1024
    private val over = (cap + 1024).toInt()
    private val chunk = ByteArray(64 * 1024) { 'x'.code.toByte() }

    private fun server(handle: (HttpExchange) -> Unit): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> runCatching { handle(ex) }; ex.close() }
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.start()
        servers += s
        return "http://127.0.0.1:${s.address.port}"
    }

    /** [n] bytes of `x`, chunked (no Content-Length) unless [sized]. */
    private fun body(ex: HttpExchange, type: String, n: Int, sized: Boolean = false) {
        ex.responseHeaders.add("Content-Type", type)
        ex.sendResponseHeaders(200, if (sized) n.toLong() else 0)
        var left = n
        runCatching {
            while (left > 0) {
                val k = minOf(left, chunk.size)
                ex.responseBody.write(chunk, 0, k)
                left -= k
            }
        }
    }

    private fun Throwable.tooLarge() = McpReplyCaps.hit(this)

    @Test
    fun `a body over the cap fails, whether or not it says its length, and the client still works`() = runBlocking<Unit> {
        val url = server { ex ->
            when (ex.requestURI.path) {
                "/chunked" -> body(ex, "application/json", over)
                "/sized" -> body(ex, "application/json", over, sized = true)
                else -> body(ex, "application/json", 2)
            }
        }
        val http = mcpHttpClient(OkHttpClient(), cap)
        val chunked = assertFailsWith<Exception> { http.get("$url/chunked").bodyAsText() }
        assertTrue(chunked.tooLarge(), chunked.toString())
        val sized = assertFailsWith<Exception> { http.get("$url/sized").bodyAsText() }
        assertTrue(sized.tooLarge(), sized.toString())
        assertEquals("xx", http.get("$url/small").bodyAsText())
    }

    @Test
    fun `the standalone GET event stream is capped per event, never for its total`() = runBlocking<Unit> {
        val event = "data: " + "y".repeat(64 * 1024) + "\n\n"
        val url = server { ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            runCatching {
                if (ex.requestURI.path == "/one-big") {
                    ex.responseBody.write("data: ".toByteArray())
                    var left = over
                    while (left > 0) { val k = minOf(left, chunk.size); ex.responseBody.write(chunk, 0, k); left -= k }
                    ex.responseBody.write("\n\n".toByteArray())
                } else {
                    // 30 events of 64 KB: four times the cap in all, each well under it; CRLF line ends on half of them.
                    repeat(30) { i -> ex.responseBody.write((if (i % 2 == 0) event else event.replace("\n", "\r\n")).toByteArray()) }
                }
            }
        }
        val http = mcpHttpClient(OkHttpClient(), cap)
        val big = assertFailsWith<Exception> { http.get("$url/one-big").bodyAsText() }
        assertTrue(big.tooLarge(), big.toString())
        val channel = http.get("$url/many").bodyAsChannel()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = channel.readAvailable(buffer)
            if (n < 0) break
            total += n
        }
        assertTrue(total > 3 * cap, "$total")
    }

    /** A Streamable HTTP MCP server with `big` (a reply over the cap, as JSON or as one event) and `small`. */
    private fun mcpServer(stream: Boolean): String = server { ex ->
        if (ex.requestMethod != "POST") {
            ex.sendResponseHeaders(405, -1)
            return@server
        }
        val msg = Json.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
        val id = msg["id"]
        if (id == null) {
            ex.sendResponseHeaders(202, -1)
            return@server
        }
        val result = when (msg["method"]?.jsonPrimitive?.content) {
            "initialize" -> buildJsonObject {
                put("protocolVersion", msg["params"]!!.jsonObject["protocolVersion"]!!)
                putJsonObject("capabilities") { putJsonObject("tools") {} }
                putJsonObject("serverInfo") { put("name", "fake"); put("version", "1") }
            }
            "tools/list" -> buildJsonObject {
                putJsonArray("tools") {
                    for (name in listOf("big", "small", "many")) add(buildJsonObject {
                        put("name", name); put("description", name)
                        putJsonObject("inputSchema") { put("type", "object") }
                        putJsonObject("annotations") { put("readOnlyHint", true) }
                    })
                }
            }
            else -> {
                val tool = msg["params"]!!.jsonObject["name"]!!.jsonPrimitive.content
                buildJsonObject { putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", if (tool == "big") "z".repeat(over) else "fine") }) } }
            }
        }
        val reply = buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) }.toString()
        val tool = msg["params"]?.jsonObject?.get("name")?.jsonPrimitive?.content
        if (tool == "many") {
            // A POST reply as an event stream: many small log events, then the result. Each is far under the cap; all of
            // them are over it, and Ktor keeps a POST's whole reply in memory before the SDK reads it.
            val log = buildJsonObject {
                put("jsonrpc", "2.0"); put("method", "notifications/message")
                putJsonObject("params") { put("level", "info"); put("data", "w".repeat(16 * 1024)) }
            }.toString()
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            runCatching {
                repeat((over / (16 * 1024)) + 8) { ex.responseBody.write("event: message\ndata: $log\n\n".toByteArray()) }
                ex.responseBody.write("event: message\ndata: $reply\n\n".toByteArray())
            }
            return@server
        }
        if (stream) {
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            runCatching { ex.responseBody.write("event: message\ndata: $reply\n\n".toByteArray()) }
        } else {
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, 0)
            runCatching { ex.responseBody.write(reply.toByteArray()) }
        }
    }

    private fun args(tool: String) = JsonObject(mapOf("connector" to JsonPrimitive("remote"), "tool" to JsonPrimitive(tool), "arguments" to JsonObject(emptyMap())))

    private fun callsThroughMcp(stream: Boolean) = runBlocking<Unit> {
        val g = TestGraph(scope)
        g.mcp.replyCap = cap
        g.home.addConnector(Connector(id = "remote", kind = "mcp", name = "Remote", description = "d", baseUrl = mcpServer(stream) + "/mcp", auth = Connector.Auth("none"), createdBy = "user"))
        val call = g.tools.registry["mcp_call"]!!
        val error = withTimeout(60_000) { assertFailsWith<ToolException> { call.execute(args("big")) } }
        assertTrue("“Remote” replied with more than 16 MB" in error.message.orEmpty(), error.message)
        val next = withTimeout(60_000) { call.execute(args("small")) }
        assertTrue("fine" in next.content, next.content)
    }

    @Test
    fun `one cap everywhere, the SDK's own frame limit, and its exception counts as a hit`() {
        assertEquals(16L * 1024 * 1024, McpReplyCaps.MAX_BYTES)
        assertTrue("more than 16 MB" in McpReplyCaps.message("Remote"))
        assertTrue(McpReplyCaps.hit(IllegalStateException("send failed", io.modelcontextprotocol.kotlin.sdk.shared.TooLongFrameException(20_000_000, 16_777_216))))
        assertTrue(McpReplyCaps.hit(OutOfMemoryError()))
    }

    @Test
    fun `a POST reply of many small events over the cap fails the call, and the next call works`() = runBlocking<Unit> {
        val g = TestGraph(scope)
        g.mcp.replyCap = cap
        g.home.addConnector(Connector(id = "remote", kind = "mcp", name = "Remote", description = "d", baseUrl = mcpServer(stream = true) + "/mcp", auth = Connector.Auth("none"), createdBy = "user"))
        val call = g.tools.registry["mcp_call"]!!
        val error = withTimeout(60_000) { assertFailsWith<ToolException> { call.execute(args("many")) } }
        assertTrue("“Remote” replied with more than 16 MB" in error.message.orEmpty(), error.message)
        val next = withTimeout(60_000) { call.execute(args("small")) }
        assertTrue("fine" in next.content, next.content)
    }

    @Test
    fun `an error reply is cut quietly, so its status still shows`() = runBlocking<Unit> {
        val url = server { ex -> body(ex, "text/html", over * 2) }
        val unauthorized = server { ex ->
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(401, 0)
            runCatching { var left = over * 2; while (left > 0) { val k = minOf(left, chunk.size); ex.responseBody.write(chunk, 0, k); left -= k } }
        }
        val http = mcpHttpClient(OkHttpClient(), cap)
        val response = http.get("$unauthorized/mcp")
        assertEquals(401, response.status.value)
        assertEquals(McpReplyCaps.ERROR_BODY_BYTES.toInt(), response.bodyAsText().length)
        // A success of the same size still fails.
        assertTrue(assertFailsWith<Exception> { http.get("$url/mcp").bodyAsText() }.tooLarge())
    }

    @Test
    fun `a JSON reply over the cap fails the call with Locus's words, and the next call works`() = callsThroughMcp(stream = false)

    @Test
    fun `one event over the cap fails the call with Locus's words, and the next call works`() = callsThroughMcp(stream = true)
}
