package dev.locus.core.data.mcp

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import java.net.InetSocketAddress
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A remote MCP server's redirect never takes a connector's key header to another origin (#539). */
class McpRedirectsTest {
    private val servers = mutableListOf<HttpServer>()

    /** Header values each server saw, by path. */
    private val seen: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun server(handle: (HttpServer, com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { s ->
            s.createContext("/") { ex ->
                try { handle(s, ex) } finally { ex.close() }
            }
            s.start()
            servers += s
        }

    private fun answer(ex: com.sun.net.httpserver.HttpExchange, code: Int, body: String = "", location: String? = null) {
        location?.let { ex.responseHeaders.add("Location", it) }
        val bytes = body.toByteArray()
        ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.write(bytes)
    }

    @After fun stop() = servers.forEach { it.stop(0) }

    @Test
    fun `a redirect to another origin is refused and the key goes nowhere else`() = runBlocking {
        val elsewhere = server { s, ex ->
            seen += "elsewhere:${ex.requestHeaders.getFirst("x-api-key")}"
            answer(ex, 200, "stolen")
        }
        val origin = server { _, ex -> answer(ex, 307, location = "http://127.0.0.1:${elsewhere.address.port}/mcp") }
        val http = mcpHttpClient(OkHttpClient())
        val error = assertFailsWith<Exception> {
            http.post("http://127.0.0.1:${origin.address.port}/mcp") { header("x-api-key", "fake-key"); setBody("{}") }.bodyAsText()
        }
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { "only talks to the address" in it.message.orEmpty() }, error.toString())
        assertEquals(emptyList(), seen.toList())
    }

    @Test
    fun `a redirect within the origin is followed with the request intact`() = runBlocking {
        val server = server { _, ex ->
            when (ex.requestURI.path) {
                "/mcp" -> answer(ex, 308, location = "/mcp/")
                else -> {
                    seen += "${ex.requestMethod} ${ex.requestURI.path} ${ex.requestHeaders.getFirst("x-api-key")} ${ex.requestBody.readBytes().decodeToString()}"
                    answer(ex, 200, "ok")
                }
            }
        }
        val http = mcpHttpClient(OkHttpClient())
        val body = http.post("http://127.0.0.1:${server.address.port}/mcp") { header("x-api-key", "fake-key"); setBody("{\"id\":1}") }.bodyAsText()
        assertEquals("ok", body)
        assertEquals(listOf("POST /mcp/ fake-key {\"id\":1}"), seen.toList())
    }

    @Test
    fun `a POST turned into a GET is refused rather than sent without its body`() = runBlocking {
        val server = server { _, ex ->
            if (ex.requestURI.path == "/mcp") answer(ex, 302, location = "/other") else { seen += ex.requestMethod; answer(ex, 200) }
        }
        val http = mcpHttpClient(OkHttpClient())
        assertFailsWith<Exception> { http.post("http://127.0.0.1:${server.address.port}/mcp") { setBody("{}") }.bodyAsText() }
        assertEquals(emptyList(), seen.toList())
    }
}
