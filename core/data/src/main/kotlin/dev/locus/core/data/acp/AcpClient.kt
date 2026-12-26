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

    /** A notification other than session/update: a vendor's own (`_kiro.dev/metadata`). Ignored unless the host reads it. */
    fun onNotification(method: String, params: JsonObject) = Unit

    /** The option the user picked, or null when the turn was cancelled first (outcome "cancelled"). */
    suspend fun requestPermission(request: AcpPermissionRequest): String?

    /** fs/read_text_file. Only called when the client was built with files on. */
    suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?): String

    /** fs/write_text_file. Only called when the client was built with files on. */
    suspend fun writeTextFile(sessionId: String, path: String, content: String)

    /**
     * elicitation/create: the agent asks the user ([AcpElicitation], form or URL mode); returns what they did.
     * Only called when the client was built with elicitation on.
     */
    suspend fun elicit(request: AcpElicitation): AcpElicitAnswer = notOffered("elicitation/create")

    /** terminal/create: starts [request]'s command; returns the terminal's id. Only called when the client was built with terminals on. */
    suspend fun createTerminal(sessionId: String, request: AcpTerminalRequest): String = notOffered("terminal/create")

    /** terminal/output: what it printed so far, and its exit once it has ended. */
    suspend fun terminalOutput(sessionId: String, terminalId: String): AcpTerminalOutput = notOffered("terminal/output")

    /** terminal/wait_for_exit: returns once the command has ended. */
    suspend fun waitForTerminalExit(sessionId: String, terminalId: String): AcpTerminalExit = notOffered("terminal/wait_for_exit")

    /** terminal/kill: stops the command; the terminal stays until released. */
    suspend fun killTerminal(sessionId: String, terminalId: String): Unit = notOffered("terminal/kill")

    /** terminal/release: stops the command if it still runs and forgets the terminal. */
    suspend fun releaseTerminal(sessionId: String, terminalId: String): Unit = notOffered("terminal/release")
}

/** [blocks] with the first text [AcpClient.worded]: an agent reads a command there only. */
internal fun AcpClient.wordedIn(blocks: List<AcpPromptBlock>): List<AcpPromptBlock> =
    blocks.mapIndexed { i, b -> if (i == 0 && b is AcpPromptBlock.Text) AcpPromptBlock.Text(worded(b.text)) else b }

/** How the turn ended that [answer] ([AcpRequests.expect]) belongs to; returns when it ends. */
internal suspend fun promptAnswer(answer: kotlinx.coroutines.CompletableDeferred<JsonElement>): AcpStopReason = stopReason(answer.await())

private fun stopReason(result: JsonElement): AcpStopReason = AcpStopReason.of(result.obj()?.get("stopReason").str())

private fun notOffered(method: String): Nothing = throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: $method")

/**
 * Locus as an ACP client, protocol version 1 (agentclientprotocol.com/protocol/v1; schema-v1.35.0).
 *
 * Capabilities are what Locus really does for this agent: [files] (fs/read_text_file and
 * fs/write_text_file) and [terminals] (terminal/create and the other terminal methods, run in Locus's
 * Linux in the session's folder) only for an agent on the phone, where the project's folder is Locus's to
 * guard; [terminalAuth] (AuthMethodTerminal, where Locus opens its terminal) likewise. Boolean session
 * options are taken (session.configOptions.boolean). With [elicitation], the agent may ask the user questions
 * (elicitation/create, form and URL mode, protocol/v1/elicitation); without it Claude drops AskUserQuestion and
 * Codex answers its own questions with nothing. A method Locus doesn't offer is answered "method not found".
 */
class AcpClient(
    internal val transport: AcpTransport,
    scope: CoroutineScope,
    private val host: AcpClientHost,
    private val files: Boolean,
    private val terminalAuth: Boolean,
    private val clientVersion: String = "1",
    private val terminals: Boolean = false,
    private val elicitation: Boolean = false,
    /** The user's words as this agent gets them, in every message that goes to it ([PhoneModes.worded]). */
    internal val worded: (String) -> String = { it },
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
                        put("terminal", terminals)
                        put("auth", buildJsonObject { put("terminal", terminalAuth) })
                        // Each mode explicitly: an empty object advertises none (protocol/v1/elicitation, "Checking support").
                        if (elicitation) {
                            put(
                                "elicitation",
                                buildJsonObject {
                                    put("form", JsonObject(emptyMap()))
                                    put("url", JsonObject(emptyMap()))
                                },
                            )
                        }
                        // Boolean options (fast mode…) are shown as switches (ClientSessionCapabilities.configOptions).
                        put("session", buildJsonObject { put("configOptions", buildJsonObject { put("boolean", JsonObject(emptyMap())) }) })
                        put("_meta", COPILOT_META)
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
        transport.kept?.greeted(result.toString())
        val info = AcpAgentInfo.parse(result)
        if (info.protocolVersion != PROTOCOL_VERSION) throw AcpVersionException(info.protocolVersion)
        return info
    }

    /** `authenticate` with an agent-handled method (not a terminal one: those run in a terminal). */
    suspend fun authenticate(methodId: String, timeout: Duration? = null) {
        connection.request("authenticate", buildJsonObject { put("methodId", methodId) }, timeout)
    }

    /**
     * `session/new` in [cwd] (absolute, as the agent sees it), with [told] added to its system prompt ([putTold]). No MCP
     * servers: Locus's connectors stay in Locus.
     */
    suspend fun newSession(cwd: String, timeout: Duration? = null, told: String? = null): AcpSessionStart {
        val result = connection.request(
            "session/new",
            buildJsonObject {
                put("cwd", cwd)
                put("mcpServers", JsonArray(emptyList()))
                putTold(told)
            },
            timeout,
        )
        val o = result.obj() ?: throw AcpException(AcpException.INTERNAL_ERROR, "session/new returned no session")
        val id = o["sessionId"].str() ?: throw AcpException(AcpException.INTERNAL_ERROR, "session/new returned no session id")
        return AcpSessionStart.of(id, o)
    }

    /** `session/load`: the agent replays the conversation as session/update notifications, then answers. */
    suspend fun loadSession(sessionId: String, cwd: String, timeout: Duration? = null, told: String? = null): AcpSessionStart {
        val result = connection.request(
            "session/load",
            buildJsonObject {
                put("sessionId", sessionId)
                put("cwd", cwd)
                put("mcpServers", JsonArray(emptyList()))
                putTold(told)
            },
            timeout,
        )
        return AcpSessionStart.of(sessionId, result.obj())
    }

    /** `session/prompt` with [blocks] (text first, then files and pictures); returns when the turn ends. */
    suspend fun prompt(sessionId: String, blocks: List<AcpPromptBlock>): AcpStopReason {
        val result = connection.request(
            AcpRequests.PROMPT,
            buildJsonObject {
                put("sessionId", sessionId)
                put("prompt", buildJsonArray { wordedIn(blocks).forEach { add(it.toJson()) } })
            },
        )
        return stopReason(result)
    }

    /** `session/prompt` with one text block. */
    suspend fun prompt(sessionId: String, text: String): AcpStopReason = prompt(sessionId, listOf(AcpPromptBlock.Text(text)))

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
                val request = AcpPermissionRequest.parse(params) ?: invalid("Malformed permission request")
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
            "elicitation/create" -> {
                if (!elicitation) notFound(method)
                // A mode Locus didn't advertise, or a malformed request: -32602, as the spec says.
                val request = AcpElicitation.parse(params, form = true, url = true) ?: invalid("Unsupported or malformed elicitation")
                host.elicit(request).toJson()
            }
            "fs/read_text_file", "fs/write_text_file" -> file(method, params)
            "terminal/create", "terminal/output", "terminal/wait_for_exit", "terminal/kill", "terminal/release" -> terminal(method, params)
            else -> notFound(method)
        }

        private suspend fun file(method: String, params: JsonObject): JsonElement {
            if (!files) notFound(method)
            val session = params.required("sessionId")
            val path = params.required("path")
            if (method == "fs/read_text_file") {
                val text = host.readTextFile(session, path, params["line"].long()?.toInt(), params["limit"].long()?.toInt())
                return buildJsonObject { put("content", text) }
            }
            host.writeTextFile(session, path, params.required("content"))
            return JsonObject(emptyMap())
        }

        private suspend fun terminal(method: String, params: JsonObject): JsonElement {
            if (!terminals) notFound(method)
            val session = params.required("sessionId")
            if (method == "terminal/create") {
                val request = AcpTerminalRequest.parse(params) ?: invalid("command is required")
                return buildJsonObject { put("terminalId", host.createTerminal(session, request)) }
            }
            val id = params.required("terminalId")
            return when (method) {
                "terminal/output" -> host.terminalOutput(session, id).toJson()
                "terminal/wait_for_exit" -> host.waitForTerminalExit(session, id).toJson()
                "terminal/kill" -> JsonObject(emptyMap()).also { host.killTerminal(session, id) }
                else -> JsonObject(emptyMap()).also { host.releaseTerminal(session, id) }
            }
        }

        private fun JsonObject.required(name: String): String = this[name].str() ?: invalid("$name is required")

        private fun invalid(message: String): Nothing = throw AcpException(AcpException.INVALID_PARAMS, message)

        private fun notFound(method: String): Nothing = throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: $method")

        override suspend fun notification(method: String, params: JsonObject) {
            val session = params["sessionId"].str()
            val update = params["update"].obj()
            if (method == "session/update") {
                if (session != null && update != null) host.onUpdate(session, AcpUpdate.parse(update))
            } else {
                host.onNotification(method, params)
            }
        }
    }

    companion object {
        /** The ACP major version Locus speaks: v1, "a single integer" (protocol/v1/initialization). */
        const val PROTOCOL_VERSION = 1

        /**
         * GitHub Copilot's own client capability, in its `_meta` namespace (other agents ignore it, protocol/v1/extensibility).
         * Since Copilot CLI 1.0.127, "in manual permission mode, ACP sessions ask before running read-only shell commands
         * … unless … the client opts in with `approveReadOnlyShellCommands: true`" (github.com/github/copilot-cli releases,
         * v1.0.127). Opting in keeps `ls` and `git status` running without a card each, as they did with 1.0.122; writes,
         * other commands and paths outside the project still ask. The release note doesn't say where the flag goes:
         * `clientCapabilities._meta["github.com/copilot"]` is where other ACP clients send it. If that's wrong, Copilot
         * only asks more often.
         */
        internal val COPILOT_META: JsonObject = buildJsonObject {
            put("github.com/copilot", buildJsonObject { put("approveReadOnlyShellCommands", true) })
        }
    }
}

/** The agent only speaks another protocol version. */
class AcpVersionException(val version: Int) : Exception("The agent speaks ACP version $version; Locus speaks version ${AcpClient.PROTOCOL_VERSION}.")
