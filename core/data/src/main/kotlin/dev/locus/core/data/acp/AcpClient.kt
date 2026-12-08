package dev.locus.core.data.acp

import dev.locus.core.data.acp.AcpConnection.Companion.long
import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration

/**
 * What Locus does for the agent: shows its updates, asks the user, and (for an agent on the phone)
 * reads and writes the project's files.
 */
interface AcpClientHost {
    fun onUpdate(sessionId: String, update: AcpUpdate)

    /** The option the user picked, or null when the turn was cancelled first (outcome "cancelled"). */
    suspend fun requestPermission(request: AcpPermissionRequest): String?

    /** fs/read_text_file. Only called when the client was built with files on. */
    suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?): String

    /** fs/write_text_file. Only called when the client was built with files on. */
    suspend fun writeTextFile(sessionId: String, path: String, content: String)
}

/**
 * Locus as an ACP client, protocol version 1 (agentclientprotocol.com/protocol/v1; schema-v1.35.0).
 *
 * Capabilities are what Locus really does for this agent: [files] (fs/read_text_file and
 * fs/write_text_file) only for an agent on the phone, where the project's folder is Locus's to guard;
 * [terminalAuth] (AuthMethodTerminal, where Locus opens its terminal) likewise. The terminal methods are never
 * advertised (docs/design/external-agents.md, "Protocol subset"), so a request for it is answered
 * "method not found", like any other method Locus doesn't implement.
 */
class AcpClient(
    private val transport: AcpTransport,
    scope: CoroutineScope,
    private val host: AcpClientHost,
    private val files: Boolean,
    private val terminalAuth: Boolean,
    private val clientVersion: String = "1",
) {
    val connection = AcpConnection(transport, scope, Handler())

    fun start() = connection.start()

    /**
     * `initialize`. Throws [AcpVersionException] when the agent answers with a version other than 1:
     * "If the Client does not support the version specified by the Agent in the initialize response,
     * the Client SHOULD close the connection and inform the user" (protocol/v1/initialization).
     */
    suspend fun initialize(timeout: Duration? = null): AcpAgentInfo {
        val result = connection.request(
            "initialize",
            buildJsonObject {
                put("protocolVersion", PROTOCOL_VERSION)
                put(
                    "clientCapabilities",
                    buildJsonObject {
                        put(
                            "fs",
                            buildJsonObject {
                                put("readTextFile", files)
                                put("writeTextFile", files)
                            },
                        )
                        put("terminal", false)
                        put("auth", buildJsonObject { put("terminal", terminalAuth) })
                    },
                )
                put(
                    "clientInfo",
                    buildJsonObject {
                        put("name", "locus")
                        put("title", "Locus")
                        put("version", clientVersion)
                    },
                )
            },
            timeout,
        )
        val info = AcpAgentInfo.parse(result)
        if (info.protocolVersion != PROTOCOL_VERSION) throw AcpVersionException(info.protocolVersion)
        return info
    }

    /** `authenticate` with an agent-handled method (not a terminal one: those run in a terminal). */
    suspend fun authenticate(methodId: String, timeout: Duration? = null) {
        connection.request("authenticate", buildJsonObject { put("methodId", methodId) }, timeout)
    }

    /** `session/new` in [cwd] (absolute, as the agent sees it). No MCP servers: Locus's connectors stay in Locus. */
    suspend fun newSession(cwd: String, timeout: Duration? = null): AcpSessionStart {
        val result = connection.request(
            "session/new",
            buildJsonObject {
                put("cwd", cwd)
                put("mcpServers", JsonArray(emptyList()))
            },
            timeout,
        )
        val o = result.obj() ?: throw AcpException(AcpException.INTERNAL_ERROR, "session/new returned no session")
        val id = o["sessionId"].str() ?: throw AcpException(AcpException.INTERNAL_ERROR, "session/new returned no session id")
        return AcpSessionStart(id, AcpModes.parse(o["modes"]))
    }

    /** `session/load`: the agent replays the conversation as session/update notifications, then answers. */
    suspend fun loadSession(sessionId: String, cwd: String, timeout: Duration? = null): AcpSessionStart {
        val result = connection.request(
            "session/load",
            buildJsonObject {
                put("sessionId", sessionId)
                put("cwd", cwd)
                put("mcpServers", JsonArray(emptyList()))
            },
            timeout,
        )
        return AcpSessionStart(sessionId, AcpModes.parse(result.obj()?.get("modes")))
    }

    /** `session/prompt` with one text block; returns when the turn ends. */
    suspend fun prompt(sessionId: String, text: String): AcpStopReason {
        val result = connection.request(
            "session/prompt",
            buildJsonObject {
                put("sessionId", sessionId)
                put(
                    "prompt",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", text)
                            },
                        )
                    },
                )
            },
        )
        return AcpStopReason.of(result.obj()?.get("stopReason").str())
    }

    /** `session/cancel` (a notification): the agent ends the turn with stopReason "cancelled". */
    suspend fun cancel(sessionId: String) {
        connection.notify("session/cancel", buildJsonObject { put("sessionId", sessionId) })
    }

    suspend fun setMode(sessionId: String, modeId: String) {
        connection.request(
            "session/set_mode",
            buildJsonObject {
                put("sessionId", sessionId)
                put("modeId", modeId)
            },
        )
    }

    suspend fun stop() = connection.stop()

    /** The end of what the agent wrote to stderr, for the chat's error details. */
    fun stderrTail(): String = transport.stderrTail()

    private inner class Handler : AcpConnection.Handler {
        override suspend fun request(method: String, params: JsonObject): JsonElement = when (method) {
            "session/request_permission" -> {
                val request = AcpPermissionRequest.parse(params) ?: throw AcpException(AcpException.INVALID_PARAMS, "Malformed permission request")
                val choice = host.requestPermission(request)
                buildJsonObject {
                    put(
                        "outcome",
                        buildJsonObject {
                            if (choice == null) {
                                put("outcome", "cancelled")
                            } else {
                                put("outcome", "selected")
                                put("optionId", choice)
                            }
                        },
                    )
                }
            }
            "fs/read_text_file" -> {
                if (!files) throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: $method")
                val session = params["sessionId"].str() ?: throw AcpException(AcpException.INVALID_PARAMS, "sessionId is required")
                val path = params["path"].str() ?: throw AcpException(AcpException.INVALID_PARAMS, "path is required")
                val text = host.readTextFile(session, path, params["line"].long()?.toInt(), params["limit"].long()?.toInt())
                buildJsonObject { put("content", text) }
            }
            "fs/write_text_file" -> {
                if (!files) throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: $method")
                val session = params["sessionId"].str() ?: throw AcpException(AcpException.INVALID_PARAMS, "sessionId is required")
                val path = params["path"].str() ?: throw AcpException(AcpException.INVALID_PARAMS, "path is required")
                val content = params["content"].str() ?: throw AcpException(AcpException.INVALID_PARAMS, "content is required")
                host.writeTextFile(session, path, content)
                JsonObject(emptyMap())
            }
            else -> throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: $method")
        }

        override suspend fun notification(method: String, params: JsonObject) {
            val session = params["sessionId"].str()
            val update = params["update"].obj()
            if (method == "session/update" && session != null && update != null) host.onUpdate(session, AcpUpdate.parse(update))
        }
    }

    companion object {
        /** The ACP major version Locus speaks: v1, "a single integer" (protocol/v1/initialization). */
        const val PROTOCOL_VERSION = 1
    }
}

data class AcpSessionStart(val sessionId: String, val modes: AcpModes?)

/** The agent only speaks another protocol version. */
class AcpVersionException(val version: Int) : Exception("The agent speaks ACP version $version; Locus speaks version ${AcpClient.PROTOCOL_VERSION}.")
