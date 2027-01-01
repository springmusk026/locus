package dev.locus.core.data.mcp

import com.sun.net.httpserver.HttpServer
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.mcp.OAuthSession
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ExactCall
import dev.locus.core.model.RememberedApproval
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Renewing a remote server's sign-in and connecting to it (docs/design/mcp-connectors.md, "Renewing a sign-in"): what a
 * failure says, that a stopped chat says nothing about the server, and that one server never holds up another.
 */
class McpSignInRenewalTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val graph = TestGraph(scope)
    private val servers = mutableListOf<HttpServer>()
    private val released = CountDownLatch(1)

    @After
    fun tearDown() {
        released.countDown()
        servers.forEach { it.stop(0) }
        scope.cancel()
    }

    /** A Streamable HTTP MCP server with one tool, which doesn't list it for the token [refused]; it tells [asked] about each request and then waits while [held]. */
    private fun server(held: Boolean = false, asked: CompletableDeferred<Unit> = CompletableDeferred(), refused: String? = null): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            asked.complete(Unit)
            if (held) released.await(30, TimeUnit.SECONDS)
            runCatching {
                val msg = ex.requestBody.readBytes().decodeToString().ifEmpty { null }?.let { Json.parseToJsonElement(it).jsonObject }
                val id = msg?.get("id")
                if (msg?.get("method")?.jsonPrimitive?.content == "tools/list" && ex.requestHeaders.getFirst("Authorization") == "Bearer $refused") {
                    val answer = """{"jsonrpc":"2.0","id":$id,"error":{"code":-32001,"message":"Token expired"}}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(401, answer.size.toLong())
                    ex.responseBody.write(answer)
                } else if (id == null) {
                    ex.sendResponseHeaders(if (msg == null) 405 else 202, -1)
                } else {
                    val answer = buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", id)
                        putJsonObject("result") {
                            if (msg["method"]!!.jsonPrimitive.content == "initialize") {
                                put("protocolVersion", msg["params"]!!.jsonObject["protocolVersion"]!!)
                                putJsonObject("capabilities") { putJsonObject("tools") {} }
                                putJsonObject("serverInfo") { put("name", "fake"); put("version", "1") }
                            } else {
                                putJsonArray("tools") { add(buildJsonObject { put("name", "look"); putJsonObject("inputSchema") { put("type", "object") } }) }
                            }
                        }
                    }.toString().toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, answer.size.toLong())
                    ex.responseBody.write(answer)
                }
            }
            ex.close()
        }
        s.start()
        servers += s
        return "http://127.0.0.1:${s.address.port}/mcp"
    }

    private suspend fun connector(id: String, url: String, expiresIn: Long? = null) {
        val auth = if (expiresIn == null) Connector.Auth("none") else Connector.Auth("oauth", secret = "$id-oauth")
        graph.home.addConnector(Connector(id = id, kind = "mcp", name = id, description = "d", baseUrl = url, auth = auth))
        if (expiresIn != null) {
            val session = OAuthSession(
                issuer = "https://auth.test", clientId = "c", tokenEndpoint = "https://auth.test/token", resource = url,
                accessToken = "old", refreshToken = "rt-1", expiresAt = System.currentTimeMillis() + expiresIn,
            )
            graph.secrets.put(SecretStore.mcpOAuthSession("$id-oauth"), Json.encodeToString(OAuthSession.serializer(), session))
        }
    }

    private suspend fun stored(id: String) =
        Json.decodeFromString(OAuthSession.serializer(), graph.secrets.get(SecretStore.mcpOAuthSession("$id-oauth"))!!)

    private suspend fun failure(id: String) = assertFailsWith<ToolException> { graph.mcp.use(id) { } }.message.orEmpty()

    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun `only a sign-in the server refuses is reported as one to do again`() = runBlocking<Unit> {
        connector("notes", server(), expiresIn = -1_000)
        graph.http = { throw java.io.IOException("Unable to resolve host") }
        val offline = failure("notes")
        assertTrue("try again later" in offline && "Unable to resolve host" in offline, offline)
        assertFalse("Ask " in offline, offline)

        graph.http = { respond("down", HttpStatusCode.ServiceUnavailable) }
        val down = failure("notes")
        assertTrue("try again later" in down && "503" in down, down)

        graph.http = { respond("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest, json) }
        val refused = failure("notes")
        assertTrue("Ask the user to sign in again" in refused, refused)
        assertTrue("notes" in graph.mcp.health.value.failing)
    }

    @Test
    fun `renewing a refused sign-in keeps what the user allowed, and new settings drop it`() = runBlocking<Unit> {
        connector("notes", server(refused = "old"), expiresIn = 3_600_000)
        val rule = RememberedApproval("r", "mcp_call", ApprovalScopeKind.VALUE, ExactCall("notes", "server", "look", "hash", JsonObject(emptyMap())).value)
        graph.settingsRepository.addRememberedApproval(rule)
        suspend fun rules() = graph.settingsRepository.current().rememberedApprovals
        graph.http = { respond("""{"access_token":"new","token_type":"Bearer","expires_in":3600}""", HttpStatusCode.OK, json) }

        val refused = assertFailsWith<ToolException> { graph.mcp.use("notes") { it.listTools() } }.message.orEmpty()
        assertTrue("refused the sign-in" in refused, refused)
        assertEquals(1, rules().size)
        assertEquals(listOf("look"), graph.mcp.tools("notes").map { it.name })
        assertEquals("new", stored("notes").accessToken)
        assertEquals(1, rules().size)
        graph.mcp.forget("notes")
        assertTrue(rules().isEmpty())
    }

    @Test
    fun `a token that is still good is used when renewing it fails`() = runBlocking<Unit> {
        connector("notes", server(), expiresIn = 30_000)
        graph.http = { respond("down", HttpStatusCode.ServiceUnavailable) }
        assertEquals("old", graph.mcpSignIn.accessToken("notes-oauth", stored("notes").resource))
        assertEquals(listOf("look"), graph.mcp.tools("notes").map { it.name })
        assertTrue(graph.requests.isNotEmpty())
    }

    @Test
    fun `a chat stopped while the sign-in is renewed leaves the server's state alone, and the renewal is kept`() = runBlocking<Unit> {
        connector("notes", server(), expiresIn = -1_000)
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        graph.http = {
            asked.complete(Unit)
            answer.await()
            respond("""{"access_token":"new","refresh_token":"rt-2","expires_in":3600}""", headers = json)
        }
        val call = scope.async { graph.mcp.use("notes") { } }
        withTimeout(LIMIT) { asked.await() }
        call.cancel()
        assertFailsWith<CancellationException> { withTimeout(LIMIT) { call.await() } }
        assertTrue(graph.mcp.health.value.failing.isEmpty(), graph.mcp.health.value.toString())
        answer.complete(Unit)
        withTimeout(LIMIT) { while (stored("notes").refreshToken != "rt-2") yield() }
        assertEquals("new", stored("notes").accessToken)
    }

    @Test
    fun `a chat stopped while it connects leaves the server's state alone`() = runBlocking<Unit> {
        val asked = CompletableDeferred<Unit>()
        connector("slow", server(held = true, asked))
        val call = scope.async { graph.mcp.tools("slow") }
        withTimeout(LIMIT) { asked.await() }
        call.cancel()
        assertFailsWith<CancellationException> { withTimeout(LIMIT) { call.await() } }
        assertTrue(graph.mcp.health.value.failing.isEmpty(), graph.mcp.health.value.toString())
    }

    @Test
    fun `a server that doesn't answer holds up no other`() = runBlocking<Unit> {
        val asked = CompletableDeferred<Unit>()
        connector("slow", server(held = true, asked))
        connector("quick", server())
        val slow = scope.async { runCatching { graph.mcp.tools("slow") } }
        withTimeout(LIMIT) { asked.await() }
        assertEquals(listOf("look"), withTimeout(LIMIT) { graph.mcp.tools("quick") }.map { it.name })
        withTimeout(LIMIT) { graph.mcp.forget("quick") }
        assertTrue(slow.isActive)
    }

    @Test
    fun `looking for a server's sign-in ends as cancelled when it's cancelled`() = runBlocking<Unit> {
        val asked = CompletableDeferred<Unit>()
        graph.http = {
            asked.complete(Unit)
            CompletableDeferred<Unit>().await()
            respond("")
        }
        var end: Throwable? = null
        val look = scope.async {
            try {
                graph.mcpSignIn.requiresSignIn("https://mcp.test/mcp")
            } catch (e: Exception) {
                end = e
                throw e
            }
        }
        withTimeout(LIMIT) { asked.await() }
        look.cancel()
        withTimeout(LIMIT) { look.join() }
        assertTrue(end is CancellationException, end.toString())
    }

    private companion object {
        const val LIMIT = 10_000L
    }
}
