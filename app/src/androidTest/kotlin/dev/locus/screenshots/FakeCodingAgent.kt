package dev.locus.screenshots

import dev.locus.core.data.acp.AcpEnd
import dev.locus.core.data.acp.AcpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * An ACP agent played in-process for the store screenshots: it answers initialize and session/new,
 * and hands session/prompt to [onPrompt], which sends updates and requests and may never return
 * (a turn left waiting on a permission). Nothing runs on the phone and nothing reaches a network.
 */
class FakeCodingAgent(private val scope: CoroutineScope, private val onPrompt: suspend FakeCodingAgent.() -> Unit) : AcpTransport {
    private val toClient = Channel<String>(Channel.UNLIMITED)
    @Volatile private var closed = false

    override suspend fun readLine(): String? = toClient.receiveCatching().getOrNull()

    override suspend fun writeLine(line: String) {
        if (closed) throw java.io.IOException("closed")
        val message = Json.parseToJsonElement(line).jsonObject
        val method = (message["method"] as? JsonPrimitive)?.content ?: return
        val id = message["id"] ?: return
        scope.launch {
            when (method) {
                "initialize" -> respond(id, buildJsonObject {
                    put("protocolVersion", 1)
                    put("agentCapabilities", buildJsonObject { put("loadSession", false) })
                    put("agentInfo", buildJsonObject { put("name", "claude-code"); put("version", "2.1.0") })
                })
                "session/new" -> respond(id, buildJsonObject { put("sessionId", SESSION) })
                "session/prompt" -> {
                    onPrompt()
                    respond(id, buildJsonObject { put("stopReason", "end_turn") })
                }
                else -> send(buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", id)
                    put("error", buildJsonObject { put("code", -32601); put("message", "no $method") })
                })
            }
        }
    }

    fun send(o: JsonObject) {
        toClient.trySend(Json.encodeToString(JsonObject.serializer(), o))
    }

    private fun respond(id: JsonElement, result: JsonElement) = send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) })

    /** A `session/update` notification with [update]. */
    fun update(update: JsonObject) = send(buildJsonObject {
        put("jsonrpc", "2.0"); put("method", "session/update")
        put("params", buildJsonObject { put("sessionId", SESSION); put("update", update) })
    })

    /** A request to the client that is never waited for (its answer is ignored). */
    fun request(id: Int, method: String, params: JsonObject) = send(buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params)
    })

    override suspend fun close() {
        closed = true
        toClient.close()
    }

    override fun stderrTail(): String = ""

    override fun ended(): AcpEnd? = if (closed) AcpEnd.Stopped else null

    companion object {
        const val SESSION = "demo-session"
    }
}
