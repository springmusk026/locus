package dev.locus.core.data.acp

import dev.locus.core.data.acp.AcpConnection.Companion.arr
import dev.locus.core.data.acp.AcpConnection.Companion.bool
import dev.locus.core.data.acp.AcpConnection.Companion.long
import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/*
 * The ACP v1 messages Locus reads, parsed leniently from JSON (field names from schema/v1/schema.json,
 * release schema-v1.36.1, 2026-12-07; rechecked against schema-v1.39.0, 2026-12-16). An unknown or malformed part is skipped, never fatal: the schema
 * marks most fields "x-deserialize-default-on-error", and agents add fields between releases.
 */

/** What `initialize` answered. */
data class AcpAgentInfo(
    val protocolVersion: Int,
    val name: String?,
    val title: String?,
    val version: String?,
    val loadSession: Boolean,
    val promptImage: Boolean,
    val authMethods: List<AcpAuthMethod>,
    /** promptCapabilities.embeddedContext: a file's text may go in the prompt as a `resource` block. */
    val promptEmbedded: Boolean = false,
    /** promptCapabilities.audio: a recording may go in the prompt as an `audio` block. */
    val promptAudio: Boolean = false,
    /** sessionCapabilities.list: `session/list` lists the agent's earlier sessions. */
    val listSessions: Boolean = false,
    /** sessionCapabilities.resume: `session/resume` picks a session up again without replaying it. */
    val resumeSession: Boolean = false,
    /**
     * `_meta.steering.supported`: the agent takes `_session/steering`, a message joining the running turn (codex-acp and
     * claude-agent-acp, a pre-standard extension; codex-acp docs/steering.md).
     */
    val steering: Boolean = false,
    /** sessionCapabilities.title: `session/set_title` renames a session (protocol/v1/session-titles). */
    val setTitle: Boolean = false,
    /** sessionCapabilities.close: `session/close` ends a session's work and frees it (protocol/v1/session-setup, "Closing"). */
    val closeSession: Boolean = false,
    /** sessionCapabilities.delete: `session/delete` takes a session out of its list (protocol/v1/session-delete). */
    val deleteSession: Boolean = false,
    /** agentCapabilities.auth.status: `auth/status` says whether a sign-in is needed (protocol/v1/authentication). */
    val authStatus: Boolean = false,
    /** sessionCapabilities.systemPrompt: opening a session may add text to the agent's own prompt (protocol/v1/session-setup). */
    val systemPrompt: Boolean = false,
) {
    /** The agent's own name for itself, for the chat header when the user started a custom agent. */
    val displayName: String? get() = title?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() }

    companion object {
        fun parse(result: JsonElement): AcpAgentInfo {
            val o = result.obj() ?: JsonObject(emptyMap())
            val caps = o["agentCapabilities"].obj()
            val info = o["agentInfo"].obj()
            val prompt = caps?.get("promptCapabilities").obj()
            val sessions = caps?.get("sessionCapabilities").obj()
            val auth = caps?.get("auth").obj()
            return AcpAgentInfo(
                protocolVersion = o["protocolVersion"].long()?.toInt() ?: -1,
                name = info?.get("name").str(),
                title = info?.get("title").str(),
                version = info?.get("version").str(),
                loadSession = caps?.get("loadSession").bool() == true,
                promptImage = prompt?.get("image").bool() == true,
                authMethods = AcpAuthMethod.parseAll(o["authMethods"]),
                promptEmbedded = prompt?.get("embeddedContext").bool() == true,
                promptAudio = prompt?.get("audio").bool() == true,
                // A capability is an object when supported, null or missing when not (SessionCapabilities).
                listSessions = sessions?.get("list") is JsonObject,
                resumeSession = sessions?.get("resume") is JsonObject,
                steering = o["_meta"].obj()?.get("steering").obj()?.get("supported").bool() == true,
                setTitle = sessions?.get("title") is JsonObject,
                closeSession = sessions?.get("close") is JsonObject,
                deleteSession = sessions?.get("delete") is JsonObject,
                authStatus = auth?.get("status") is JsonObject,
                systemPrompt = sessions?.get("systemPrompt") is JsonObject,
            )
        }
    }
}

/**
 * One way the agent signs in (AuthMethod). [terminal]: the client runs the agent again with [args] in
 * a terminal for the user (AuthMethodTerminal); otherwise the agent handles it on `authenticate`.
 */
@Serializable
data class AcpAuthMethod(
    val id: String,
    val name: String,
    val description: String? = null,
    val terminal: Boolean = false,
    val args: List<String> = emptyList(),
) {
    companion object {
        fun parseAll(element: JsonElement?): List<AcpAuthMethod> = element.arr().mapNotNull { e ->
            val o = e.obj() ?: return@mapNotNull null
            val id = o["id"].str() ?: return@mapNotNull null
            AcpAuthMethod(
                id = id,
                name = o["name"].str() ?: id,
                description = o["description"].str(),
                terminal = o["type"].str() == "terminal",
                args = o["args"].arr().mapNotNull { it.str() },
            )
        }
    }
}

@Serializable
data class AcpMode(val id: String, val name: String, val description: String? = null)

/** SessionModeState: the modes the agent offers and the current one. */
@Serializable
data class AcpModes(val current: String, val available: List<AcpMode>) {
    fun with(current: String) = copy(current = current)

    companion object {
        fun parse(element: JsonElement?): AcpModes? {
            val o = element.obj()
            val modes = o?.get("availableModes").arr().mapNotNull { m ->
                val mo = m.obj() ?: return@mapNotNull null
                val id = mo["id"].str() ?: return@mapNotNull null
                AcpMode(id, mo["name"].str() ?: id, mo["description"].str())
            }
            val current = o?.get("currentModeId").str()
            return if (current == null || modes.isEmpty()) null else AcpModes(current, modes)
        }
    }
}

/** StopReason: why a prompt turn ended. */
enum class AcpStopReason(val wire: String) {
    END_TURN("end_turn"),
    MAX_TOKENS("max_tokens"),
    MAX_TURN_REQUESTS("max_turn_requests"),
    REFUSAL("refusal"),
    CANCELLED("cancelled"),
    ;

    companion object {
        fun of(wire: String?) = entries.firstOrNull { it.wire == wire } ?: END_TURN
    }
}

/** ToolCallStatus. */
@Serializable
enum class AcpToolStatus(val wire: String) {
    PENDING("pending"),
    IN_PROGRESS("in_progress"),
    COMPLETED("completed"),
    FAILED("failed"),
    ;

    companion object {
        fun of(wire: String?) = entries.firstOrNull { it.wire == wire }
    }
}

/** ToolKind. */
@Serializable
enum class AcpToolKind(val wire: String) {
    READ("read"),
    EDIT("edit"),
    DELETE("delete"),
    MOVE("move"),
    SEARCH("search"),
    EXECUTE("execute"),
    THINK("think"),
    FETCH("fetch"),
    SWITCH_MODE("switch_mode"),
    OTHER("other"),
    ;

    companion object {
        fun of(wire: String?) = entries.firstOrNull { it.wire == wire }
    }
}

/** ToolCallContent: what a tool call shows. Text is capped for storage (a command's output can be huge). */
@Serializable
sealed interface AcpToolContent {
    /** [cut]: the agent sent more than this, or something Locus can't show. */
    @Serializable
    data class Text(val text: String, val cut: Boolean = false) : AcpToolContent

    /** A file change: [oldText] null for a new file. [path] is absolute, as the agent names it. */
    @Serializable
    data class Diff(val path: String, val oldText: String?, val newText: String) : AcpToolContent

    /**
     * A terminal the agent made with terminal/create and shows in the call. Live output is in
     * [ExternalChatState.terminals]; once the terminal is released (or the turn ends) its last output and
     * exit are kept here, so the chat shows them after a restart.
     */
    @Serializable
    data class Terminal(
        val id: String,
        val output: String? = null,
        val exitCode: Int? = null,
        val signal: String? = null,
        val truncated: Boolean = false,
    ) : AcpToolContent

    /** A file or picture the tool call shows ([ExternalFile]: saved by Locus, or a path on the agent's machine). */
    @Serializable
    data class File(val file: ExternalFile) : AcpToolContent

    companion object {
        const val MAX_TEXT = 20_000
        const val MAX_DIFF = 400_000

        fun parseAll(element: JsonElement?): List<AcpToolContent> = element.arr().map { parse(it) ?: Text("", cut = true) }

        private fun parse(element: JsonElement): AcpToolContent? {
            val o = element.obj() ?: return null
            return when (o["type"].str()) {
                "content" -> ExternalFile.of(o["content"])?.let { File(it) }
                    ?: (ExternalFile.webLink(o["content"]) ?: AcpContentBlock.text(o["content"]))?.let { Text(it.take(MAX_TEXT), cut = it.length > MAX_TEXT) }
                "diff" -> diff(o)
                "terminal" -> o["terminalId"].str()?.let { Terminal(it) }
                else -> null
            }
        }

        private fun diff(o: JsonObject): AcpToolContent? {
            val path = o["path"].str()
            val new = o["newText"].str()
            val old = o["oldText"].str()
            return when {
                path == null || new == null -> null
                new.length + (old?.length ?: 0) > MAX_DIFF -> Text("$path (too large to show)", cut = true)
                else -> Diff(path, old, new)
            }
        }
    }
}

/** A tool call as it stands, after every update so far. */
@Serializable
data class AcpToolCall(
    val id: String,
    val title: String,
    val kind: AcpToolKind = AcpToolKind.OTHER,
    val status: AcpToolStatus = AcpToolStatus.PENDING,
    val content: List<AcpToolContent> = emptyList(),
    val locations: List<AcpLocation> = emptyList(),
    /** rawInput, compact, for the card's details. */
    val input: String? = null,
) {
    /** [patch] applied: a field the update leaves out stays as it was (ToolCallUpdate). */
    fun apply(patch: AcpToolCallPatch) = copy(
        title = patch.title ?: title,
        kind = patch.kind ?: kind,
        status = patch.status ?: status,
        content = patch.content ?: content,
        locations = patch.locations ?: locations,
        input = patch.input ?: input,
    )
}

/** ToolCallUpdate: only what changed. Also the tool call a permission request is about. */
data class AcpToolCallPatch(
    val id: String,
    val title: String? = null,
    val kind: AcpToolKind? = null,
    val status: AcpToolStatus? = null,
    val content: List<AcpToolContent>? = null,
    val locations: List<AcpLocation>? = null,
    val input: String? = null,
) {
    fun toCall() = AcpToolCall(id, title ?: "", kind ?: AcpToolKind.OTHER, status ?: AcpToolStatus.PENDING, content.orEmpty(), locations.orEmpty(), input)

    companion object {
        fun parse(o: JsonObject): AcpToolCallPatch? {
            val id = o["toolCallId"].str() ?: return null
            return AcpToolCallPatch(
                id = id,
                title = o["title"].str(),
                kind = AcpToolKind.of(o["kind"].str()),
                status = AcpToolStatus.of(o["status"].str()),
                content = o["content"]?.takeUnless { it is JsonNull }?.let { AcpToolContent.parseAll(it) },
                locations = o["locations"]?.takeUnless { it is JsonNull }?.arr()?.mapNotNull { AcpLocation.parse(it) },
                input = o["rawInput"]?.takeUnless { it is JsonNull }?.toString()?.take(AcpToolContent.MAX_TEXT),
            )
        }
    }
}

/** PlanEntry, with its status as the wire name ("pending", "in_progress", "completed"). */
@Serializable
data class AcpPlanEntry(val content: String, val status: String)

/** AvailableCommand: a slash command the agent offers; [hint] says what to type after it (UnstructuredCommandInput). */
@Serializable
data class AcpCommand(val name: String, val description: String? = null, val hint: String? = null) {
    /** The command's word without a leading `/` (Kiro's extension names them with one). */
    val word: String get() = name.removePrefix("/")
}

/** ContentBlock, read as text: images, audio and resources become a short placeholder. */
object AcpContentBlock {
    fun text(element: JsonElement?): String? {
        val o = element.obj() ?: return null
        return when (o["type"].str()) {
            "text" -> o["text"].str()
            "resource_link" -> o["title"].str() ?: o["name"].str() ?: o["uri"].str()
            "resource" -> o["resource"].obj()?.let { r -> r["text"].str() ?: r["uri"].str() }
            "image" -> "[image]"
            "audio" -> "[audio]"
            else -> null
        }
    }
}

/** One `session/update`, the kinds Locus shows. Others ([Other]) are ignored. */
sealed interface AcpUpdate {
    data class AgentText(val text: String, val messageId: String?) : AcpUpdate

    /** A file or picture in the agent's reply (an image, audio or resource block, or a link to a local file). */
    data class AgentFile(val file: ExternalFile, val messageId: String?) : AcpUpdate
    data class Thought(val text: String) : AcpUpdate

    /** The user's own message streamed back, as session/load replays history. */
    data class UserText(val text: String) : AcpUpdate
    data class ToolCall(val call: AcpToolCall) : AcpUpdate
    data class ToolCallUpdate(val patch: AcpToolCallPatch) : AcpUpdate
    data class Plan(val entries: List<AcpPlanEntry>) : AcpUpdate
    data class ModeChanged(val modeId: String) : AcpUpdate
    data class Commands(val commands: List<AcpCommand>) : AcpUpdate
    data class Title(val title: String) : AcpUpdate

    /**
     * Credits a turn used, as Kiro's V3 engine reports them at the turn's end: a session_info_update whose
     * `_meta.kiro.kind` is `turn_completion` ([QuotaParsers.kiroTurnCredits]).
     */
    data class Metering(val credits: Double) : AcpUpdate

    /** config_option_update: the whole set of the session's options, as they stand now. */
    data class ConfigOptions(val options: List<AcpConfigOption>) : AcpUpdate

    /**
     * usage_update: tokens in the context now, the window's size, and the session's cost so far. [planLimit]: the plan
     * window claude-agent-acp attaches in `_meta` (`_claude/rateLimit`) after a turn, when it does.
     */
    data class Usage(val usage: AcpUsage, val planLimit: QuotaWindow? = null) : AcpUpdate

    /** A usage_update Locus can't read as context use that still carries a plan window ([Usage.planLimit]). */
    data class PlanLimit(val window: QuotaWindow) : AcpUpdate

    /**
     * Kiro's word on a message steered into the running turn (`_session/steer`), in a session_info_update's
     * `_meta.kiro`: [injected] is the message id it read ("steering_injected"); [cleared] the ids the turn ended
     * without reading ("steering_cleared"), which go as the next prompt instead.
     */
    data class Steering(val injected: String? = null, val cleared: List<String> = emptyList()) : AcpUpdate
    data class Other(val kind: String?) : AcpUpdate

    companion object {
        /** One `session/update`; a kind Locus doesn't know, or one it can't read, is [Other]. */
        fun parse(update: JsonObject): AcpUpdate {
            val kind = update["sessionUpdate"].str()
            val parsed = when (kind) {
                "agent_message_chunk", "agent_thought_chunk", "user_message_chunk" -> chunk(kind, update)
                "tool_call" -> AcpToolCallPatch.parse(update)?.let { ToolCall(it.toCall()) }
                "tool_call_update" -> AcpToolCallPatch.parse(update)?.let { ToolCallUpdate(it) }
                "plan" -> plan(update)
                "available_commands_update" -> commands(update)
                else -> session(kind, update)
            }
            return parsed ?: Other(kind)
        }

        /** The updates about the session itself: its mode, title, options and usage. */
        private fun session(kind: String?, update: JsonObject): AcpUpdate? = when (kind) {
            "current_mode_update" -> update["currentModeId"].str()?.let { ModeChanged(it) }
            "session_info_update" -> QuotaParsers.kiroTurnCredits(update["_meta"].obj())?.let { Metering(it) }
                ?: kiroSteering(update)
                ?: update["title"].str()?.takeIf { it.isNotBlank() }?.let { Title(it) }
            "config_option_update" -> ConfigOptions(AcpConfigOption.parseAll(update["configOptions"]))
            "usage_update" -> {
                val limit = QuotaParsers.claudeRateLimit(update["_meta"].obj())
                AcpUsage.parse(update)?.let { Usage(it, limit) } ?: limit?.let { PlanLimit(it) }
            }
            else -> null
        }

        /** Kiro's steering_injected or steering_cleared (kiro-cli 3.11), else null. */
        private fun kiroSteering(update: JsonObject): AcpUpdate? {
            val kiro = update["_meta"].obj()?.get("kiro").obj() ?: return null
            return when (kiro["kind"].str()) {
                "steering_injected" -> kiro["messageId"].str()?.let { Steering(injected = it) }
                "steering_cleared" -> Steering(cleared = kiro["messageIds"].arr().mapNotNull { it.str() })
                else -> null
            }
        }

        private fun chunk(kind: String, update: JsonObject): AcpUpdate? {
            // A file or a web link in the reply; thoughts and the user's text with one keep reading as text.
            val content = update["content"]
            val id = update["messageId"].str()
            val reply = if (kind == "agent_message_chunk") {
                ExternalFile.of(content)?.let { AgentFile(it, id) } ?: ExternalFile.webLink(content)?.let { AgentText(it, id) }
            } else {
                null
            }
            return reply ?: textChunk(kind, update)
        }

        private fun textChunk(kind: String, update: JsonObject): AcpUpdate? = AcpContentBlock.text(update["content"])?.let {
            when (kind) {
                "agent_message_chunk" -> AgentText(it, update["messageId"].str())
                "agent_thought_chunk" -> Thought(it)
                else -> UserText(it)
            }
        }

        private fun plan(update: JsonObject) = Plan(
            update["entries"].arr().mapNotNull { e ->
                val o = e.obj() ?: return@mapNotNull null
                AcpPlanEntry(o["content"].str() ?: return@mapNotNull null, o["status"].str() ?: "pending")
            },
        )

        private fun commands(update: JsonObject) = Commands(
            update["availableCommands"].arr().mapNotNull { c ->
                val o = c.obj() ?: return@mapNotNull null
                AcpCommand(o["name"].str() ?: return@mapNotNull null, o["description"].str(), o["input"].obj()?.get("hint").str()?.takeIf { it.isNotBlank() })
            },
        )
    }
}

/** PermissionOptionKind. */
enum class AcpOptionKind(val wire: String) {
    ALLOW_ONCE("allow_once"),
    ALLOW_ALWAYS("allow_always"),
    REJECT_ONCE("reject_once"),
    REJECT_ALWAYS("reject_always"),
    ;

    val allows: Boolean get() = this == ALLOW_ONCE || this == ALLOW_ALWAYS

    companion object {
        fun of(wire: String?) = entries.firstOrNull { it.wire == wire }
    }
}

data class AcpPermissionOption(val id: String, val name: String, val kind: AcpOptionKind?)

/** `session/request_permission`: the tool call it's about and the agent's own options. */
data class AcpPermissionRequest(val sessionId: String, val toolCall: AcpToolCallPatch, val options: List<AcpPermissionOption>) {
    companion object {
        fun parse(params: JsonObject): AcpPermissionRequest? {
            val session = params["sessionId"].str()
            val call = params["toolCall"].obj()?.let { AcpToolCallPatch.parse(it) }
            val options = params["options"].arr().mapNotNull { e ->
                val o = e.obj() ?: return@mapNotNull null
                val id = o["optionId"].str() ?: return@mapNotNull null
                AcpPermissionOption(id, o["name"].str() ?: id, AcpOptionKind.of(o["kind"].str()))
            }
            return if (session == null || call == null) null else AcpPermissionRequest(session, call, options)
        }
    }
}
