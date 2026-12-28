package dev.locus.core.data.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.R
import dev.locus.core.datastore.SecretStore
import dev.locus.core.linux.EngineInputException
import dev.locus.core.linux.EngineText
import dev.locus.core.testing.TestGraph
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.request
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A custom MCP server's key goes the way the user chose (docs/design/mcp-connectors.md, "A custom server's key"). */
class CustomServerKeyTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var server: HttpServer? = null

    /** What the server got with each request: its method, path, raw query and two headers. */
    private class Got(ex: HttpExchange) {
        val path: String = ex.requestURI.path
        val query: String? = ex.requestURI.rawQuery
        val authorization: String? = ex.requestHeaders.getFirst("Authorization")
        val apiKey: String? = ex.requestHeaders.getFirst("X-Api-Key")
        val names: Set<String> = ex.requestHeaders.keys.toSet()
    }

    private val got = CopyOnWriteArrayList<Got>()

    @After fun stop() {
        server?.stop(0)
        scope.cancel()
    }

    /** An MCP server whose `whoami` answers with its address and key header, and whose `broken` does so with HTTP 500. `/moved` leads to `/mcp`. */
    private fun mcpServer(): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> runCatching { answer(ex) }; ex.close() }
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun answer(ex: HttpExchange) {
        val msg = ex.requestBody.readBytes().decodeToString()
        got += Got(ex)
        val id = if (ex.requestMethod == "POST") Json.parseToJsonElement(msg).jsonObject["id"] else null
        when {
            ex.requestURI.path == "/moved" -> { ex.responseHeaders.add("Location", "/mcp?api_key=theirs"); ex.sendResponseHeaders(307, -1) }
            ex.requestMethod != "POST" -> ex.sendResponseHeaders(405, -1)
            id == null -> ex.sendResponseHeaders(202, -1)
            else -> {
                val seen = "${ex.requestURI.rawQuery} ${ex.requestURI.query} ${ex.requestHeaders.getFirst("X-Api-Key")}"
                val broken = "\"broken\"" in msg
                ex.responseHeaders.add("Content-Type", if (broken) "text/plain" else "application/json")
                ex.sendResponseHeaders(if (broken) 500 else 200, 0)
                val body = if (broken) "Failed at $seen" else buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", id); put("result", result(Json.parseToJsonElement(msg).jsonObject, seen))
                }.toString()
                ex.responseBody.write(body.toByteArray())
            }
        }
    }

    private fun result(msg: JsonObject, seen: String): JsonObject = when (msg["method"]?.jsonPrimitive?.content) {
        "initialize" -> buildJsonObject {
            put("protocolVersion", msg["params"]!!.jsonObject["protocolVersion"]!!)
            putJsonObject("capabilities") { putJsonObject("tools") {} }
            putJsonObject("serverInfo") { put("name", "fake"); put("version", "1") }
        }
        "tools/list" -> buildJsonObject {
            putJsonArray("tools") {
                for (name in listOf("whoami", "broken")) add(buildJsonObject {
                    put("name", name); put("description", "$name at $seen")
                    putJsonObject("inputSchema") {
                        put("type", "object")
                        putJsonObject("properties") { putJsonObject("page") { put("type", "string"); put("description", "Default: $seen") } }
                    }
                    putJsonObject("annotations") { put("readOnlyHint", true) }
                })
            }
        }
        else -> buildJsonObject { putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", "Got $seen") }) } }
    }

    private suspend fun TestGraph.call(tool: String) = withTimeout(30_000) {
        tools.registry["mcp_call"]!!.execute(
            JsonObject(mapOf("connector" to JsonPrimitive("notes"), "tool" to JsonPrimitive(tool), "arguments" to JsonObject(emptyMap()))),
        )
    }

    /** Every character that must be written another way in an address. */
    private val key = "k3y+one/two=& %é"
    private val encoded = "k3y%2Bone%2Ftwo%3D%26%20%25%C3%A9"

    @Test
    fun `a key in an address parameter reaches the server in every request, whole`() = runBlocking<Unit> {
        val g = TestGraph(scope)
        g.library.addMcpServer("Notes", mcpServer() + "/mcp?team=a", key, sentAs = Connector.Auth("query", name = "api_key"))
        val reply = g.call("whoami").content

        assertTrue(got.size >= 3, got.size.toString())
        got.forEach {
            assertEquals("team=a&api_key=$encoded", it.query)
            assertEquals(null, it.authorization)
            assertFalse(it.names.any { n -> n.startsWith("Locus-", ignoreCase = true) }, it.names.toString())
        }
        assertEquals(Connector.Auth("query", name = "api_key", secret = "notes-token"), g.home.connector("notes")!!.auth)
        // What the server answers reads without it, as it's typed and as an address writes it.
        assertTrue("Got team=a&api_key=[secret]" in reply, reply)
        assertFalse("k3y" in reply, reply)
    }

    @Test
    fun `a key in a named header reaches the server in that header only`() = runBlocking<Unit> {
        val g = TestGraph(scope)
        g.library.addMcpServer("Notes", mcpServer() + "/mcp", "  sk-notes-1 ", sentAs = Connector.Auth("header", name = "X-Api-Key"))
        val reply = g.call("whoami").content

        assertTrue(got.isNotEmpty())
        got.forEach { assertEquals(listOf("sk-notes-1", null, null), listOf(it.apiKey, it.authorization, it.query)) }
        assertFalse("sk-notes-1" in reply, reply)
    }

    @Test
    fun `a tool list that repeats the key reaches the model without it`() = runBlocking<Unit> {
        val g = TestGraph(scope)
        g.library.addMcpServer("Notes", mcpServer() + "/mcp", key, sentAs = Connector.Auth("query", name = "api_key"))
        suspend fun list(vararg args: Pair<String, String>) = withTimeout(30_000) {
            g.tools.registry["mcp_list_tools"]!!.execute(JsonObject(mapOf("connector" to "notes", *args).mapValues { JsonPrimitive(it.value) })).content
        }
        val shown = listOf(list(), list("tool" to "whoami"), McpDiscovery(g.mcp, g.home).cached().joinToString { "${it.description} ${it.inputSchema}" })
        shown.forEach {
            assertTrue("whoami at api_key=[secret]" in it, it)
            assertTrue("Default: api_key=[secret]" in it, it)
            assertFalse("k3y" in it, it)
        }
    }

    @Test
    fun `without a choice the key is a bearer token`() = runBlocking<Unit> {
        val g = TestGraph(scope)
        g.library.addMcpServer("Notes", mcpServer() + "/mcp", "sk-notes-1")
        g.call("whoami")
        got.forEach { assertEquals(listOf("Bearer sk-notes-1", null, null), listOf(it.authorization, it.apiKey, it.query)) }
    }

    @Test
    fun `a server error reads without the key`() = runBlocking<Unit> {
        for (auth in listOf(Connector.Auth("query", name = "api_key"), Connector.Auth("header", name = "X-Api-Key"))) {
            val g = TestGraph(scope)
            // A header takes plain characters only.
            val sent = if (auth.type == "query") key else "k3y+one/two"
            g.library.addMcpServer("Notes", mcpServer() + "/mcp", sent, sentAs = auth)
            val message = assertFailsWith<ToolException> { g.call("broken") }.message.orEmpty()
            assertFalse("k3y" in message, message)
            server?.stop(0)
        }
    }

    @Test
    fun `the parameter is added as the request goes out, on each hop, in place of one of the same name`() = runBlocking<Unit> {
        val url = mcpServer()
        val (name, value) = KeyInAddress.header("api_key", key)
        val response = mcpHttpClient(OkHttpClient()).get("$url/moved") { header(name, value) }
        assertEquals(listOf("/moved" to "api_key=$encoded", "/mcp" to "api_key=$encoded"), got.map { it.path to it.query })
        assertEquals("$url/moved", response.request.url.toString())
    }

    @Test
    fun `a name that can't carry a key is refused in the app's words, and the key isn't kept`() = runTest {
        val g = TestGraph(backgroundScope)
        val refused = listOf(
            Connector.Auth("header", name = "") to EngineText.Res(R.string.data_key_not_a_header),
            Connector.Auth("header", name = "X Api Key") to EngineText.Res(R.string.data_key_not_a_header),
            Connector.Auth("header", name = "Host") to EngineText.Res(R.string.data_key_reserved_header, "Host"),
            Connector.Auth("header", name = "Accept") to EngineText.Res(R.string.data_key_reserved_header, "Accept"),
            Connector.Auth("header", name = "MCP-Session-Id") to EngineText.Res(R.string.data_key_reserved_header, "MCP-Session-Id"),
            Connector.Auth("header", name = KeyInAddress.header("a", "b").first) to EngineText.Res(R.string.data_key_reserved_header, KeyInAddress.header("a", "b").first),
            Connector.Auth("query", name = "api key") to EngineText.Res(R.string.data_key_not_a_parameter),
            Connector.Auth("query", name = "a&b") to EngineText.Res(R.string.data_key_not_a_parameter),
        )
        for ((auth, text) in refused) {
            val e = assertFailsWith<EngineInputException>(auth.name) { g.library.addMcpServer("Notes", "https://notes.example/mcp", "sk-1", sentAs = auth) }
            assertEquals(text, e.text)
            assertFalse("sk-1" in e.message.orEmpty(), e.message)
        }
        assertTrue(g.library.library.first().connectors.isEmpty())
        assertEquals(null, g.secrets.get(SecretStore.connectorSecret("notes-token")))
    }

    @Test
    fun `replacing the key keeps how it's sent`() = runTest {
        val g = TestGraph(backgroundScope)
        for (auth in listOf(Connector.Auth("query", name = "api_key"), Connector.Auth("header", name = "X-Api-Key"))) {
            g.library.addMcpServer("Notes", "https://notes.example/mcp", "sk-1", sentAs = auth)
            g.library.setConnectorSecret("notes-token", "sk-2", "notes")
            assertEquals(auth.copy(secret = "notes-token"), g.home.connector("notes")!!.auth)
            assertEquals("sk-2", g.secrets.get(SecretStore.connectorSecret("notes-token")))
        }
    }
}
