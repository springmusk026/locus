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
 * release schema-v1.35.0, 2026-11-23). An unknown or malformed part is skipped, never fatal: the schema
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
) {
    /** The agent's own name for itself, for the chat header when the user started a custom agent. */
    val displayName: String? get() = title?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() }

    companion object {
        fun parse(result: JsonElement): AcpAgentInfo {
            val o = result.obj() ?: JsonObject(emptyMap())
            val caps = o["agentCapabilities"].obj()
            val info = o["agentInfo"].obj()
            return AcpAgentInfo(
                protocolVersion = o["protocolVersion"].long()?.toInt() ?: -1,
                name = info?.get("name").str(),
                title = info?.get("title").str(),
                version = info?.get("version").str(),
                loadSession = caps?.get("loadSession").bool() == true,
                promptImage = caps?.get("promptCapabilities").obj()?.get("image").bool() == true,
                authMethods = AcpAuthMethod.parseAll(o["authMethods"]),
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
    @Serializable
    data class Text(val text: String) : AcpToolContent

    /** A file change: [oldText] null for a new file. [path] is absolute, as the agent names it. */
    @Serializable
    data class Diff(val path: String, val oldText: String?, val newText: String) : AcpToolContent

    /** A terminal created with terminal/create; Locus doesn't advertise terminals, so it only names it. */
    @Serializable
    data class Terminal(val id: String) : AcpToolContent

    companion object {
        const val MAX_TEXT = 20_000
        const val MAX_DIFF = 400_000

        fun parseAll(element: JsonElement?): List<AcpToolContent> = element.arr().mapNotNull { parse(it) }

        private fun parse(element: JsonElement): AcpToolContent? {
            val o = element.obj() ?: return null
            return when (o["type"].str()) {
                "content" -> AcpContentBlock.text(o["content"])?.let { Text(it.take(MAX_TEXT)) }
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
                new.length + (old?.length ?: 0) > MAX_DIFF -> Text("$path (too large to show)")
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
    val locations: List<String> = emptyList(),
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
    val locations: List<String>? = null,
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
                locations = o["locations"]?.takeUnless { it is JsonNull }?.arr()?.mapNotNull { it.obj()?.get("path").str() },
                input = o["rawInput"]?.takeUnless { it is JsonNull }?.toString()?.take(AcpToolContent.MAX_TEXT),
            )
        }
    }
}

/** PlanEntry, with its status as the wire name ("pending", "in_progress", "completed"). */
@Serializable
data class AcpPlanEntry(val content: String, val status: String)

/** AvailableCommand: a slash command the agent offers. */
@Serializable
data class AcpCommand(val name: String, val description: String? = null)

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
    data class Thought(val text: String) : AcpUpdate

    /** The user's own message streamed back, as session/load replays history. */
    data class UserText(val text: String) : AcpUpdate
    data class ToolCall(val call: AcpToolCall) : AcpUpdate
    data class ToolCallUpdate(val patch: AcpToolCallPatch) : AcpUpdate
    data class Plan(val entries: List<AcpPlanEntry>) : AcpUpdate
    data class ModeChanged(val modeId: String) : AcpUpdate
    data class Commands(val commands: List<AcpCommand>) : AcpUpdate
    data class Title(val title: String) : AcpUpdate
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
                "current_mode_update" -> update["currentModeId"].str()?.let { ModeChanged(it) }
                "session_info_update" -> update["title"].str()?.takeIf { it.isNotBlank() }?.let { Title(it) }
                else -> null
            }
            return parsed ?: Other(kind)
        }

        private fun chunk(kind: String, update: JsonObject): AcpUpdate? = AcpContentBlock.text(update["content"])?.let {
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
                AcpCommand(o["name"].str() ?: return@mapNotNull null, o["description"].str())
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
