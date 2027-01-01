package dev.locus.core.data.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A fake MCP server behind a fake process: newline-delimited JSON-RPC over in-memory pipes, as the
 * stdio transport specifies. It answers initialize, tools/list and tools/call for:
 * - `echo` (read-only): returns its `text` argument,
 * - `env`: returns the value of the environment variable named by `name`,
 * - `crash`: prints [crashMessage] to stderr and exits with code 3 without answering.
 * With [paging] set, tools/list answers in pages instead.
 */
class FakeStdioServer(
    /** The first [failStarts] launches print to stderr and exit before the handshake. */
    var failStarts: Int = 0,
    /** The first [crashOnList] tools/list requests crash the process. */
    var crashOnList: Int = 0,
    var crashMessage: String = "boom: fatal error",
) : StdioLauncher {
    val launches = CopyOnWriteArrayList<LocalLaunch>()
    val processes = CopyOnWriteArrayList<Proc>()

    /** Each tool's description, so a test can change it after the user approved the server. */
    @Volatile var describe: (String) -> String = { "$it tool" }

    /** Argument names in each tool's input schema. */
    @Volatile var properties: List<String> = listOf("text")

    /** Tools listed besides echo, env and crash (they answer like echo). */
    @Volatile var extraTools: List<String> = emptyList()

    /** Rewrites the tools/list reply's tools (built with [tool]), e.g. to list a name twice. */
    @Volatile var reshape: (List<JsonObject>) -> List<JsonObject> = { it }

    /**
     * One page of a tools/list reply: [tools] by name (`echo` read-only, the rest answering like it), and the
     * [next] cursor, null on the last page. Or, instead, a JSON-RPC [error] (-32602, as for an invalid cursor),
     * or a [crash] of the process.
     */
    data class Page(val tools: List<String> = emptyList(), val next: String? = null, val error: String? = null, val crash: Boolean = false)

    /**
     * When set, tools/list answers in pages: the page for the request's cursor (null on the first request),
     * and [n], the tools/list request's number from 1 across processes. Null: one page, as always.
     */
    @Volatile var paging: ((cursor: String?, n: Int) -> Page)? = null

    /** The cursor each tools/list request sent, in order (null: none). */
    val listCursors = CopyOnWriteArrayList<String?>()

    /** A tools/call reply's `content` for a tool, in place of the usual answer; null: the usual answer. */
    @Volatile var content: (tool: String) -> kotlinx.serialization.json.JsonArray? = { null }

    /** The error message the unlisted `fail` tool answers with, given the server's environment. */
    @Volatile var failMessage: (Map<String, String>) -> String = { env -> "Bad credentials: " + env.values.joinToString(" ") }

    /** The protocols it speaks. Asked in one it doesn't, it answers "Method not found", as real servers do. */
    @Volatile var speaks: Speaks = Speaks.OLD

    /** It exits when `server/discover` comes before the handshake, as some old servers do. */
    @Volatile var exitsWhenAsked = false

    /** Every line the client wrote, across processes. */
    val received = CopyOnWriteArrayList<String>()
    private val listCount = AtomicInteger()

    init {
        servers += this
    }

    override suspend fun launch(launch: LocalLaunch): StdioProcess {
        launches += launch
        return Proc(launch.env, failing = launches.size <= failStarts).also { processes += it; it.start() }
    }

    inner class Proc(private val env: Map<String, String>, private val failing: Boolean) : StdioProcess {
        private val toServer = Pipe.open()
        private val toClient = Pipe.open()
        private val errPipe = Pipe.open()
        override val stdin: OutputStream = Channels.newOutputStream(toServer.sink())
        override val stdout: InputStream = Channels.newInputStream(toClient.source())
        override val stderr: InputStream = Channels.newInputStream(errPipe.source())
        private val out = Channels.newOutputStream(toClient.sink())
        private val err = Channels.newOutputStream(errPipe.sink())

        @Volatile private var exit: Int? = null
        @Volatile var stoppedByClient = false
        override val isAlive get() = exit == null
        override val exitCode get() = exit

        override suspend fun stop() {
            stoppedByClient = true
            runCatching { stdin.close() }
            exit(exit ?: 143)
        }

        fun start() {
            thread(isDaemon = true) { serve() }
        }

        /**
         * Ends the process for good, its stdin, stdout and stderr closed on both sides, so every blocking read on
         * them (the client's transport and stderr tail, this server's own loop) returns and frees its thread.
         */
        fun end() {
            exit(exit ?: 143)
            listOf(stdin, stdout, stderr).forEach { runCatching { it.close() } }
        }

        @Synchronized
        private fun exit(code: Int) {
            if (exit != null) return
            exit = code
            runCatching { out.close() }
            runCatching { err.close() }
            runCatching { toServer.source().close() }
        }

        private fun stderr(text: String) = runCatching { err.write((text + "\n").toByteArray()); err.flush() }

        private fun send(obj: JsonObject) {
            val line = obj.toString()
            check('\n' !in line)
            synchronized(out) {
                out.write((line + "\n").toByteArray())
                out.flush()
            }
        }

        private fun serve() {
            stderr("fake server starting (stderr is just logging)")
            if (failing) {
                stderr("npm ERR! network request failed")
                exit(1)
                return
            }
            val reader = Channels.newInputStream(toServer.source()).bufferedReader()
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    received += line
                    val msg = Json.parseToJsonElement(line).jsonObject
                    val id = msg["id"] ?: continue // a notification
                    val method = msg["method"]?.jsonPrimitive?.content
                    if (method == "server/discover" && exitsWhenAsked) {
                        exit(2)
                        return
                    }
                    if (!speaks(method, msg)) {
                        send(buildJsonObject {
                            put("jsonrpc", "2.0"); put("id", id)
                            putJsonObject("error") { put("code", -32601); put("message", "Method not found") }
                        })
                        continue
                    }
                    when (method) {
                        "server/discover" -> send(result(id) {
                            putJsonArray("supportedVersions") { add(JsonPrimitive(FakeHttpMcpServer.NEW_VERSION)) }
                            putJsonObject("capabilities") { putJsonObject("tools") {} }
                        })
                        "initialize" -> send(result(id) {
                            put("protocolVersion", msg["params"]!!.jsonObject["protocolVersion"]!!)
                            putJsonObject("capabilities") { putJsonObject("tools") {} }
                            putJsonObject("serverInfo") { put("name", "fake"); put("version", "1.0") }
                        })
                        "tools/list" -> {
                            val n = listCount.incrementAndGet()
                            if (n <= crashOnList) {
                                stderr(crashMessage)
                                exit(3)
                                return
                            }
                            val cursor = (msg["params"] as? JsonObject)?.get("cursor")?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                            listCursors += cursor
                            val page = paging?.invoke(cursor, n)
                            if (page?.crash == true) {
                                stderr(crashMessage)
                                exit(3)
                                return
                            }
                            if (page?.error != null) {
                                send(buildJsonObject {
                                    put("jsonrpc", "2.0"); put("id", id)
                                    putJsonObject("error") { put("code", -32602); put("message", page.error) }
                                })
                                continue
                            }
                            val tools = page?.tools?.map { tool(it, readOnly = it == "echo") }
                                ?: (listOf(tool("echo", readOnly = true), tool("env", readOnly = false), tool("crash", readOnly = false)) + extraTools.map { tool(it, readOnly = false) })
                            send(result(id) {
                                putJsonArray("tools") { reshape(tools).forEach { add(it) } }
                                page?.next?.let { put("nextCursor", it) }
                            })
                        }
                        "tools/call" -> {
                            val params = msg["params"]!!.jsonObject
                            val args = params["arguments"]?.jsonObject ?: JsonObject(emptyMap())
                            val custom = content(params["name"]?.jsonPrimitive?.content.orEmpty())
                            if (custom != null) {
                                send(result(id) { put("content", custom) })
                                continue
                            }
                            when (params["name"]?.jsonPrimitive?.content) {
                                "crash" -> {
                                    stderr(crashMessage + " " + env.values.joinToString(" "))
                                    exit(3)
                                    return
                                }
                                "env" -> send(text(id, env[args["name"]?.jsonPrimitive?.content].orEmpty()))
                                // Not listed: an error reply that quotes the server's own key.
                                "fail" -> send(buildJsonObject {
                                    put("jsonrpc", "2.0"); put("id", id)
                                    putJsonObject("error") { put("code", -32000); put("message", failMessage(env)) }
                                })
                                else -> send(text(id, args["text"]?.jsonPrimitive?.content.orEmpty()))
                            }
                        }
                        else -> send(buildJsonObject {
                            put("jsonrpc", "2.0"); put("id", id)
                            putJsonObject("error") { put("code", -32601); put("message", "Method not found") }
                        })
                    }
                }
                exit(0) // stdin closed: exit promptly, as the spec asks
            } catch (e: Exception) {
                exit(exit ?: 0)
            }
        }
    }

    /** Whether it speaks the protocol [msg] came in: the new one says its version in every request. */
    private fun speaks(method: String?, msg: JsonObject): Boolean {
        val meta = (msg["params"] as? JsonObject)?.get("_meta") as? JsonObject
        val new = method == "server/discover" || meta?.containsKey("io.modelcontextprotocol/protocolVersion") == true
        return speaks == Speaks.BOTH || new == (speaks == Speaks.NEW)
    }

    companion object {
        private val servers = CopyOnWriteArrayList<FakeStdioServer>()

        /**
         * Ends every process of every fake server made so far. Call it in each test class's @After: a process left
         * running holds two blocking reads on Dispatchers.IO (the transport and the stderr tail), and 32 of them
         * take the whole pool, so the next server in the same test JVM never gets a thread.
         */
        fun stopAll() {
            servers.forEach { server -> server.processes.forEach { it.end() } }
            servers.clear()
        }
    }

    private fun result(id: JsonElement, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id); put("result", buildJsonObject(body))
    }

    private fun text(id: JsonElement, text: String) = result(id) {
        putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
    }

    fun tool(name: String, readOnly: Boolean, description: String = describe(name)) = buildJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") { properties.forEach { p -> putJsonObject(p) { put("type", "string") } } }
        }
        putJsonObject("annotations") { put("readOnlyHint", JsonPrimitive(readOnly)) }
    }
}
