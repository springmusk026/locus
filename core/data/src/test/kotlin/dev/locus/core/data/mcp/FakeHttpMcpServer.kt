package dev.locus.core.data.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** The protocols a fake MCP server speaks: the handshake one (up to 2025-11-25), the one of 2026-07-28, or both. */
enum class Speaks { OLD, NEW, BOTH }

/**
 * A fake remote MCP server (Streamable HTTP) that is strict about its protocol, as real ones are: a new one wants the
 * version, the method and a call's marked arguments repeated as headers and refuses the handshake; an old one knows no
 * `server/discover` and wants the session it handed out.
 */
class FakeHttpMcpServer(@Volatile var speaks: Speaks) : AutoCloseable {
    /** One request: its JSON-RPC method, its headers by lower-case name, and its params. */
    class Asked(val method: String, val headers: Map<String, String>, val params: JsonObject)

    val asked = CopyOnWriteArrayList<Asked>()
    val methods get() = asked.map { it.method }

    /** Answers `server/discover` with this HTTP status and a page instead of JSON; null: as its protocol says. */
    @Volatile var probeStatus: Int? = null

    /** Requests without this bearer token get a 401 written as a JSON-RPC error; null: no sign-in. */
    @Volatile var token: String? = null

    /** The server also offers resources. */
    @Volatile var resources: Map<String, JsonElement>? = null

    /** The server also offers skills: their entries, `skills/list`'s, and `skills/get`'s by uri. Their files are [resources]. */
    @Volatile var skills: List<JsonObject>? = null

    /** tools/list's tools. */
    @Volatile var tools: () -> List<JsonObject> = { listOf(tool("echo")) }

    /** A tools/call's `content`, given its params; notifications sent with the second argument go out first. */
    @Volatile var call: (JsonObject, (JsonObject) -> Unit) -> JsonElement = { params, _ ->
        content(params["arguments"]?.jsonObject?.get("text")?.jsonPrimitive?.content.orEmpty())
    }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex -> runCatching { answer(ex) }; ex.close() }
        executor = Executors.newCachedThreadPool()
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}/mcp"

    override fun close() = server.stop(0)

    private class Refused(val status: Int, val code: Int, message: String, val data: JsonObject? = null) : Exception(message)

    private fun answer(ex: HttpExchange) {
        if (ex.requestMethod != "POST") return ex.sendResponseHeaders(405, -1)
        val msg = Json.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
        val request = Asked(
            msg["method"]!!.jsonPrimitive.content,
            ex.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.first() },
            msg["params"] as? JsonObject ?: JsonObject(emptyMap()),
        )
        asked += request
        val status = probeStatus?.takeIf { request.method == "server/discover" }
        val id = msg["id"]
        when {
            id == null -> ex.sendResponseHeaders(202, -1)
            status != null -> reply(ex, status, "text/html", "<h1>Something broke</h1>")
            else -> respond(ex, request, id)
        }
    }

    private fun respond(ex: HttpExchange, request: Asked, id: JsonElement) {
        val notified = mutableListOf<JsonObject>()
        val result = runCatching { result(request, ex) { notified += it } }
        val refused = result.exceptionOrNull() as Refused?
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            if (refused == null) {
                put("result", result.getOrThrow())
            } else {
                putJsonObject("error") { put("code", refused.code); put("message", refused.message); refused.data?.let { put("data", it) } }
            }
        }
        if (notified.isEmpty()) return reply(ex, refused?.status ?: 200, "application/json", body.toString())
        reply(ex, 200, "text/event-stream", (notified + body).joinToString("") { "event: message\ndata: $it\n\n" })
    }

    private fun reply(ex: HttpExchange, status: Int, type: String, body: String) {
        ex.responseHeaders.add("Content-Type", type)
        val bytes = body.encodeToByteArray()
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.write(bytes)
    }

    private fun result(r: Asked, ex: HttpExchange, notify: (JsonObject) -> Unit): JsonObject {
        if (token != null && r.headers["authorization"] != "Bearer $token") throw Refused(401, -32001, "Token expired")
        val new = (r.params["_meta"] as? JsonObject)?.containsKey("io.modelcontextprotocol/protocolVersion") == true
        if (new && speaks != Speaks.OLD) checkNew(r) else checkOld(r, ex)
        fun unknown(what: String): Nothing = throw Refused(400, -32602, what)
        return when (r.method) {
            "initialize" -> buildJsonObject {
                put("protocolVersion", r.params["protocolVersion"]!!)
                capabilities()
                putJsonObject("serverInfo") { put("name", "fake"); put("version", "1") }
            }
            "server/discover" -> complete { putJsonArray("supportedVersions") { add(JsonPrimitive(NEW_VERSION)) }; capabilities() }
            // Good for a day, as far as the server is concerned.
            "tools/list" -> complete { putJsonArray("tools") { tools().forEach { add(it) } }; put("ttlMs", 86_400_000); put("cacheScope", "public") }
            "skills/list" -> complete { putJsonArray("skills") { skills.orEmpty().forEach { add(it) } } }
            "skills/get" -> {
                val skill = skills.orEmpty().firstOrNull { it["uri"] == r.params["uri"] } ?: unknown("No such skill")
                complete { put("skill", skill) }
            }
            "resources/read" -> {
                val uri = r.params["uri"]!!.jsonPrimitive.content
                complete { put("contents", resources?.get(uri) ?: unknown("Resource not found: $uri")) }
            }
            else -> {
                val content = call(r.params, notify)
                complete { put("content", content) }
            }
        }
    }

    private fun JsonObjectBuilder.capabilities() = putJsonObject("capabilities") {
        putJsonObject("tools") {}
        if (resources != null) putJsonObject("resources") {}
        if (skills != null) putJsonObject("extensions") { putJsonObject("io.modelcontextprotocol/skills") {} }
    }

    private fun complete(body: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("resultType", "complete"); body() }

    private fun checkNew(r: Asked) {
        fun mismatch(what: String): Nothing = throw Refused(400, -32020, "Header mismatch: $what")
        if (r.headers["mcp-protocol-version"] != NEW_VERSION) mismatch("MCP-Protocol-Version")
        if (r.headers["mcp-method"] != r.method) mismatch("Mcp-Method")
        val marked = tools().firstOrNull { it["name"] == r.params["name"] }?.get("inputSchema")?.jsonObject?.get("properties")?.jsonObject.orEmpty()
        marked.forEach { (name, schema) ->
            val header = (schema as JsonObject)["x-mcp-header"]?.jsonPrimitive?.content ?: return@forEach
            val sent = r.params["arguments"]?.jsonObject?.get(name)?.jsonPrimitive?.content
            if (r.headers["mcp-param-${header.lowercase()}"] != sent) mismatch("Mcp-Param-$header")
        }
    }

    private fun checkOld(r: Asked, ex: HttpExchange) {
        if (speaks == Speaks.NEW) {
            throw Refused(400, -32022, "Unsupported protocol version", buildJsonObject { putJsonArray("supported") { add(JsonPrimitive(NEW_VERSION)) }; put("requested", "2025-11-25") })
        }
        if (r.method == "initialize") return ex.responseHeaders.add("Mcp-Session-Id", "s1")
        if (r.headers["mcp-session-id"] != "s1") throw Refused(400, -32000, "Bad Request: no valid session")
    }

    companion object {
        const val NEW_VERSION = "2026-07-28"

        fun content(text: String): JsonElement = buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) }

        /** A read-only tool with a `text` argument and [properties] (name to schema). */
        fun tool(name: String, description: String = "$name tool", properties: Map<String, JsonElement> = emptyMap()) = buildJsonObject {
            put("name", name)
            put("description", description)
            putJsonObject("inputSchema") {
                put("type", "object")
                putJsonObject("properties") { putJsonObject("text") { put("type", "string") }; properties.forEach { (k, v) -> put(k, v) } }
            }
            putJsonObject("annotations") { put("readOnlyHint", true) }
        }
    }
}
