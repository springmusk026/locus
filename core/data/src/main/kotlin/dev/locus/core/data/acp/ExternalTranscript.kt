package dev.locus.core.data.acp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One row of an external-agent chat. Kept as JSON in `external_agent_chats.transcript`. */
@Serializable
sealed interface ExternalItem {
    val key: String

    @Serializable
    @SerialName("user")
    data class User(override val key: String, val text: String, val at: Long) : ExternalItem

    /** The agent's reply, Markdown, grown chunk by chunk. */
    @Serializable
    @SerialName("agent")
    data class Agent(override val key: String, val text: String, val messageId: String? = null) : ExternalItem

    @Serializable
    @SerialName("thought")
    data class Thought(override val key: String, val text: String) : ExternalItem

    @Serializable
    @SerialName("tool")
    data class Tool(override val key: String, val call: AcpToolCall) : ExternalItem

    /** Something that happened to the session, in Locus's words ([Kind]); [detail] is the agent's or the system's text. */
    @Serializable
    @SerialName("notice")
    data class Notice(override val key: String, val kind: Kind, val detail: String? = null) : ExternalItem {
        enum class Kind {
            /** The user pressed Stop; the agent ended the turn. */
            STOPPED,

            /** The agent refused to go on (stopReason "refusal"). */
            REFUSED,

            /** The agent ran out of tokens or turns (stopReason "max_tokens", "max_turn_requests"). */
            LIMIT,

            /** The agent picked the session up again after a reconnect (session/load). */
            RESUMED,

            /** It couldn't: a new session started, without the agent remembering what came before. */
            NEW_SESSION,

            /** The connection ended (exited, SSH dropped); [detail] says how. */
            ENDED,

            /** The prompt failed with an error from the agent; [detail] is its message. */
            FAILED,
        }
    }
}

/**
 * An external-agent chat's transcript and its current plan. A pure value: [apply] folds one
 * `session/update` into it, so the same updates always give the same transcript (tested without an agent).
 */
@Serializable
data class ExternalTranscript(
    val items: List<ExternalItem> = emptyList(),
    /** The agent's latest plan (a `plan` update replaces the whole list); null when it sent none this turn. */
    val plan: List<AcpPlanEntry>? = null,
    /** Next key number. */
    val next: Int = 0,
) {
    private fun key(prefix: String) = "$prefix${next}"

    fun add(item: (String) -> ExternalItem, prefix: String): ExternalTranscript = copy(items = items + item(key(prefix)), next = next + 1)

    fun user(text: String, at: Long): ExternalTranscript = add({ ExternalItem.User(it, text, at) }, "u").copy(plan = null)

    fun notice(kind: ExternalItem.Notice.Kind, detail: String? = null): ExternalTranscript = add({ ExternalItem.Notice(it, kind, detail) }, "n")

    /** The key of the turn going on: the last user message's (change tracking keys a turn by it). */
    val turnKey: String? get() = items.lastOrNull { it is ExternalItem.User }?.key

    fun tool(id: String): AcpToolCall? = (items.lastOrNull { it is ExternalItem.Tool && it.call.id == id } as ExternalItem.Tool?)?.call

    fun apply(update: AcpUpdate): ExternalTranscript = when (update) {
        is AcpUpdate.AgentText -> agentText(update)
        is AcpUpdate.Thought -> {
            val last = items.lastOrNull()
            if (last is ExternalItem.Thought) copy(items = items.dropLast(1) + last.copy(text = last.text + update.text)) else add({ ExternalItem.Thought(it, update.text) }, "t")
        }
        is AcpUpdate.ToolCall -> upsertTool(update.call.id) { it?.apply(update.call.asPatch()) ?: update.call }
        is AcpUpdate.ToolCallUpdate -> upsertTool(update.patch.id) { it?.apply(update.patch) ?: update.patch.toCall() }
        is AcpUpdate.Plan -> copy(plan = update.entries)
        // Shown elsewhere (mode switcher, title) or not at all.
        is AcpUpdate.UserText, is AcpUpdate.ModeChanged, is AcpUpdate.Commands, is AcpUpdate.Title, is AcpUpdate.Other -> this
    }

    /** A chunk of the agent's reply: joins the reply it continues (same message, or either has no id), else starts one. */
    private fun agentText(update: AcpUpdate.AgentText): ExternalTranscript {
        val last = items.lastOrNull() as? ExternalItem.Agent
        val sameMessage = update.messageId == null || last?.messageId == null || last.messageId == update.messageId
        return if (last != null && sameMessage) {
            copy(items = items.dropLast(1) + last.copy(text = last.text + update.text, messageId = last.messageId ?: update.messageId))
        } else {
            add({ ExternalItem.Agent(it, update.text, update.messageId) }, "a")
        }
    }

    /** The tool call [id] changed by [change]: in place when it's already listed, else added at the end. */
    fun upsertTool(id: String, change: (AcpToolCall?) -> AcpToolCall): ExternalTranscript {
        val at = items.indexOfLast { it is ExternalItem.Tool && it.call.id == id }
        if (at < 0) return add({ ExternalItem.Tool(it, change(null)) }, "c")
        val old = items[at] as ExternalItem.Tool
        return copy(items = items.toMutableList().also { it[at] = old.copy(call = change(old.call)) })
    }

    /** Tool calls still pending or running when the turn ended: marked failed, so no card spins forever. */
    fun settle(): ExternalTranscript = copy(
        items = items.map { i ->
            if (i is ExternalItem.Tool && (i.call.status == AcpToolStatus.PENDING || i.call.status == AcpToolStatus.IN_PROGRESS)) i.copy(call = i.call.copy(status = AcpToolStatus.FAILED)) else i
        },
    )

    fun encode(): String = JSON.encodeToString(serializer(), this)

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = false }

        /** A stored transcript; an unreadable one (from a newer version) starts empty rather than failing. */
        fun decode(text: String): ExternalTranscript = runCatching { JSON.decodeFromString(serializer(), text) }.getOrDefault(ExternalTranscript())
    }
}

/** A full tool_call as a patch, so a repeated tool_call for a known id updates it. */
internal fun AcpToolCall.asPatch() = AcpToolCallPatch(id, title.ifEmpty { null }, kind, status, content, locations, input)
