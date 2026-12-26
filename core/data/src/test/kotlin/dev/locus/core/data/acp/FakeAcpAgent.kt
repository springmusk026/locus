package dev.locus.core.data.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A scripted ACP agent behind an in-memory [AcpTransport]: the test plays the agent's side. Each message
 * the client sends is recorded in [received] and handed to [on] for its method (requests and
 * notifications), in order. The default script answers initialize, session/new and session/prompt.
 */
class FakeAcpAgent(private val scope: CoroutineScope) : AcpTransport {
    private val toClient = Channel<String>(Channel.UNLIMITED)
    private val inbox = Channel<JsonObject>(Channel.UNLIMITED)
    val received = CopyOnWriteArrayList<JsonObject>()
    private val answers = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<JsonObject>>()

    @Volatile var end: AcpEnd? = null
    @Volatile var stderr: String = ""
    @Volatile var closed = false

    /** Writes fail while nothing says yet that the connection ended, as on a socket that just broke. */
    @Volatile var failWrites = false

    var loadSession = false
    var authMethods: JsonArray = JsonArray(emptyList())
    var version = 1

    /** Handlers by method; a request's handler returns the result (or calls [error] itself and returns null). */
    val on = mutableMapOf<String, suspend FakeAcpAgent.(JsonObject) -> JsonElement?>(
        "initialize" to {
            buildJsonObject {
                put("protocolVersion", version)
                put("agentCapabilities", buildJsonObject { put("loadSession", loadSession) })
                put("agentInfo", buildJsonObject { put("name", "fake"); put("version", "1.0") })
                put("authMethods", authMethods)
            }
        },
        "session/new" to { buildJsonObject { put("sessionId", "s1") } },
        "session/prompt" to {
            update(text("Hello"))
            update(text(", world"))
            buildJsonObject { put("stopReason", "end_turn") }
        },
    )

    init {
        scope.launch {
            for (message in inbox) {
                val method = (message["method"] as? JsonPrimitive)?.content
                val id = message["id"]
                val handler = method?.let { on[it] }
                val params = message["params"]?.jsonObject ?: JsonObject(emptyMap())
                when {
                    // An answer to a request this agent made.
                    method == null -> answers.remove(id.toString())?.complete(message)
                    id == null -> handler?.invoke(this@FakeAcpAgent, params)
                    else -> scope.launch {
                        if (handler == null) {
                            error(id, -32601, "no $method")
                        } else {
                            handler.invoke(this@FakeAcpAgent, params)?.let { respond(id, it) }
                        }
                    }
                }
            }
        }
    }

    fun line(raw: String) {
        toClient.trySend(raw)
    }

    fun send(o: JsonObject) = line(Json.encodeToString(JsonObject.serializer(), o))

    fun respond(id: JsonElement, result: JsonElement) = send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) })

    fun error(id: JsonElement, code: Int, message: String, data: JsonElement? = null) =
        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("error", buildJsonObject { put("code", code); put("message", message); data?.let { put("data", it) } }) })

    fun update(update: JsonObject, session: String = "s1") =
        send(buildJsonObject { put("jsonrpc", "2.0"); put("method", "session/update"); put("params", buildJsonObject { put("sessionId", session); put("update", update) }) })

    /** Calls [method] on the client and waits for its answer (the whole response object). */
    suspend fun call(id: Int, method: String, params: JsonObject): JsonObject {
        val answer = kotlinx.coroutines.CompletableDeferred<JsonObject>()
        answers[JsonPrimitive(id).toString()] = answer
        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) })
        return answer.await()
    }

    /** The run that outlives the connection ([AcpTransport.kept]). */
    @Volatile override var kept: KeptLink? = null

    /** The program as an agent over SSH announces it ([AcpTransport.program]). */
    @Volatile override var program: RemoteProgram? = null

    /** Whether a check of the link is answered ([AcpTransport.alive]); null: never (a link that died without a word). */
    @Volatile var answering: Boolean? = true

    /** How many checks of the link it was asked, and why it was cut ([AcpTransport.drop]). */
    val checks = java.util.concurrent.atomic.AtomicInteger()
    val drops = CopyOnWriteArrayList<String>()

    override suspend fun alive(): Boolean {
        checks.incrementAndGet()
        return answering ?: kotlinx.coroutines.awaitCancellation()
    }

    override suspend fun drop(reason: String) {
        drops += reason
        disconnect(reason)
    }

    /** The SSH connection dropped ([reason]): it ends as [AcpEnd.Disconnected], and nothing more reaches it. */
    fun disconnect(reason: String? = "connection lost") {
        end = AcpEnd.Disconnected(reason)
        toClient.close()
    }

    /** The program ends by itself with [code] after printing [stderr]. */
    fun exit(code: Int, stderr: String = "") {
        this.stderr = stderr
        end = AcpEnd.Exited(code)
        toClient.close()
    }

    fun sent(method: String): List<JsonObject> = received.filter { (it["method"] as? JsonPrimitive)?.content == method }

    override suspend fun readLine(): String? = toClient.receiveCatching().getOrNull()

    override suspend fun writeLine(line: String) {
        if (closed || end != null) throw java.io.IOException("closed")
        if (failWrites) throw java.io.IOException("broken pipe")
        val o = Json.parseToJsonElement(line).jsonObject
        received += o
        inbox.trySend(o)
    }

    override suspend fun close() {
        closed = true
        toClient.close()
    }

    override fun stderrTail(): String = stderr

    override fun ended(): AcpEnd? = if (closed) AcpEnd.Stopped else end

    companion object {
        fun text(t: String) = buildJsonObject {
            put("sessionUpdate", "agent_message_chunk")
            put("content", buildJsonObject { put("type", "text"); put("text", t) })
        }

        val JsonObject.idValue: JsonElement get() = this["id"]!!
        fun JsonObject.params(): JsonObject = this["params"]!!.jsonObject
        fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.content
        fun JsonElement.o(key: String): JsonObject = jsonObject[key]!!.jsonObject
        fun JsonElement.s(key: String): String = jsonObject[key]!!.jsonPrimitive.content
    }
}
