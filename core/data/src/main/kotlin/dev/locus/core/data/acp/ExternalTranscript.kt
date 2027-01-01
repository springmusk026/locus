package dev.locus.core.data.acp

import dev.locus.core.model.ReviewAudit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One row of an external-agent chat. Kept as JSON in `external_agent_chats.transcript`. */
@Serializable
sealed interface ExternalItem {
    val key: String

    /** Its text was shortened to keep the stored transcript small ([ExternalTranscriptCap]); null when it's whole. */
    val shortened: ExternalShortened? get() = null

    /**
     * What the user sent: the text, and the files and pictures that went with it ([attachments]). [notSent]: it never
     * reached the agent ([ExternalChatState.unsent]), kept with the transcript so it still says so after a restart.
     */
    @Serializable
    @SerialName("user")
    data class User(
        override val key: String,
        val text: String,
        val at: Long,
        val attachments: List<ExternalAttachment> = emptyList(),
        val notSent: Boolean = false,
        override val shortened: ExternalShortened? = null,
    ) : ExternalItem

    /** The agent's reply, Markdown, grown chunk by chunk, and the files and pictures it handed over ([files]). */
    @Serializable
    @SerialName("agent")
    data class Agent(
        override val key: String,
        val text: String,
        val messageId: String? = null,
        val files: List<ExternalFile> = emptyList(),
        override val shortened: ExternalShortened? = null,
    ) : ExternalItem

    @Serializable
    @SerialName("thought")
    data class Thought(override val key: String, val text: String, override val shortened: ExternalShortened? = null) : ExternalItem

    @Serializable
    @SerialName("tool")
    data class Tool(
        override val key: String,
        val call: AcpToolCall,
        override val shortened: ExternalShortened? = null,
        /** What the reviewer said when Auto answered the agent's permission question about it ([ExternalAuto]); null: nobody asked it. */
        val review: ReviewAudit? = null,
    ) : ExternalItem {
        /** Auto said no to it, and the agent didn't run it. */
        val blocked: Boolean get() = review?.verdict == ReviewAudit.DENY && call.status != AcpToolStatus.COMPLETED
    }

    /**
     * "Continue on…" (docs/design/external-agents.md): this chat went on in chat [chatId] ([from] false), or goes on from it.
     * [machine] is where the other chat's agent runs; null: the phone.
     */
    @Serializable
    @SerialName("handoff")
    data class Handoff(
        override val key: String,
        val chatId: String,
        val from: Boolean,
        val machine: String? = null,
        /** [from]: what the new session starts from, sent with the user's first message. */
        val note: String = "",
        /** The agent's session that was given [note]; another one is given it again. */
        val told: String? = null,
        /** The old agent couldn't be confirmed stopped: it may still work where it was. */
        val mayStillRun: Boolean = false,
    ) : ExternalItem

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

            /** The agent picked the session up again after a reconnect (session/load or session/resume). */
            RESUMED,

            /** A session from the agent's list, picked up with session/resume: its earlier messages aren't shown. */
            RESUMED_WITHOUT_HISTORY,

            /** It couldn't: a new session started, without the agent remembering what came before. */
            NEW_SESSION,

            /** The connection ended (exited, SSH dropped); [detail] says how. */
            ENDED,

            /** The prompt failed with an error from the agent; [detail] is its message. */
            FAILED,

            /** The SSH connection dropped while this turn ran ([ExternalReconnect]): what the agent did of it is unknown. */
            DROPPED,

            /** Reconnected with session/resume after a drop: this agent can't send what it did while the connection was down. */
            RESUMED_WITHOUT_MISSED,

            /** Said once in a chat: the agent goes on working on its machine when the connection drops, for [detail] hours. */
            KEPT,

            /** The machine stopped the agent: no phone for the time the user allows ([detail] hours). */
            KEPT_LIMIT,

            /** The machine stopped the agent: its output took too much room on the disk. */
            KEPT_DISK,
        }
    }
}

/**
 * How an item was shortened for storage ([ExternalTranscriptCap]): [file] names the full text's copy in the chat's
 * own folder ([ExternalFullTexts]), null when it couldn't be kept.
 */
@Serializable
data class ExternalShortened(val file: String? = null) {
    companion object {
        /** Where text was taken out ([ExternalTranscriptCap.MARKER]): an export that puts the full text back finds the cut by it. */
        const val MARKER = ExternalTranscriptCap.MARKER
    }
}

/**
 * A file or picture sent with a message. [path]: a picture's copy in Locus's own storage (absolute), or a
 * project file as the agent sees it (`/workspace/…`); [image] says which.
 */
@Serializable
data class ExternalAttachment(val name: String, val path: String, val mimeType: String, val image: Boolean, val size: Long = 0)

/**
 * The context window as the agent last reported it (usage_update), kept so the meter shows after a restart.
 */
@Serializable
data class ExternalUsage(val used: Long, val size: Long, val cost: Double? = null, val currency: String? = null)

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
    /** The agent's last usage_update, null when it never sent one. */
    val usage: ExternalUsage? = null,
    /**
     * The last turn ended ([settle]) since the last item was added: the agent's next text is a new message, not
     * the end of the one before it.
     */
    val ended: Boolean = false,
    /** How the chat's title came about, for naming it without overriding the user ([ExternalTitles]). */
    val titles: ExternalTitles = ExternalTitles(),
    /**
     * Which of the saved runs ([KeptStore]) this transcript was saved with; 0: no turn ran on a kept agent,
     * [ExternalKept.UNSAVED]: one ran that can't be attached to again.
     */
    val kept: Long = 0,
    /** The mode the chat last showed (the agent's id for it), so a chat opened again doesn't start in a looser one ([ShownMode]). */
    val mode: String? = null,
) {
    private fun key(prefix: String) = "$prefix${next}"

    fun add(item: (String) -> ExternalItem, prefix: String): ExternalTranscript = copy(items = items + item(key(prefix)), next = next + 1, ended = false)

    fun user(text: String, at: Long, attachments: List<ExternalAttachment> = emptyList()): ExternalTranscript =
        add({ ExternalItem.User(it, text, at, attachments) }, "u").copy(plan = null)

    fun notice(kind: ExternalItem.Notice.Kind, detail: String? = null): ExternalTranscript = add({ ExternalItem.Notice(it, kind, detail) }, "n")

    /** The key of the turn going on: the last user message's (change tracking keys a turn by it). */
    val turnKey: String? get() = items.lastOrNull { it is ExternalItem.User }?.key

    fun tool(id: String): AcpToolCall? = (items.lastOrNull { it is ExternalItem.Tool && it.call.id == id } as ExternalItem.Tool?)?.call

    fun apply(update: AcpUpdate): ExternalTranscript = when (update) {
        is AcpUpdate.AgentText -> agentPart(update.messageId, update.text, null)
        is AcpUpdate.AgentFile -> agentPart(update.messageId, "", update.file)
        is AcpUpdate.Thought -> {
            val last = items.lastOrNull()
            if (last is ExternalItem.Thought && !ended) copy(items = items.dropLast(1) + last.copy(text = last.text + update.text)) else add({ ExternalItem.Thought(it, update.text) }, "t")
        }
        is AcpUpdate.ToolCall -> upsertTool(update.call.id) { it?.apply(update.call.asPatch()) ?: update.call }
        is AcpUpdate.ToolCallUpdate -> upsertTool(update.patch.id) { it?.apply(update.patch) ?: update.patch.toCall() }
        is AcpUpdate.Plan -> copy(plan = update.entries)
        is AcpUpdate.Usage -> copy(usage = ExternalUsage(update.usage.used, update.usage.size, update.usage.cost, update.usage.currency))
        // The user's own words come back only when session/load replays a session ([history]).
        // Shown elsewhere (mode switcher, options, title) or not at all.
        is AcpUpdate.UserText, is AcpUpdate.ModeChanged, is AcpUpdate.Commands, is AcpUpdate.Title, is AcpUpdate.Metering, is AcpUpdate.ConfigOptions, is AcpUpdate.PlanLimit, is AcpUpdate.Steering, is AcpUpdate.Other -> this
    }

    /**
     * [update] from a session/load that replays a session Locus has no transcript of (one picked from the
     * agent's earlier sessions): the user's messages are shown too, chunks of one message joined.
     */
    fun history(update: AcpUpdate): ExternalTranscript = when (update) {
        is AcpUpdate.UserText -> {
            val last = items.lastOrNull()
            if (last is ExternalItem.User) copy(items = items.dropLast(1) + last.copy(text = last.text + update.text)) else user(update.text, 0)
        }
        else -> apply(update)
    }

    /**
     * A chunk of the agent's reply, or a file in it: joins the reply it continues, else starts one. A chunk
     * continues the last item when that is the agent's text in the same turn with the same message id (both
     * none counts as the same: chunks of one message carry the same id or none). Another id, an id where there
     * was none or the other way round, or a turn that ended in between, starts a new message, so two messages
     * never run together. Bytes never go into the transcript: a file not saved by now shows as missing.
     */
    private fun agentPart(messageId: String?, text: String, file: ExternalFile?): ExternalTranscript {
        val kept = file?.let { if (it.inline) it.copy(data = null, text = null) else it }
        val last = items.lastOrNull() as? ExternalItem.Agent
        return if (last != null && !ended && last.messageId == messageId) {
            copy(items = items.dropLast(1) + last.copy(text = last.text + text, files = last.files + listOfNotNull(kept)))
        } else {
            add({ ExternalItem.Agent(it, text, messageId, listOfNotNull(kept)) }, "a")
        }
    }

    /** The tool call [id] changed by [change]: in place when it's already listed, else added at the end. */
    fun upsertTool(id: String, change: (AcpToolCall?) -> AcpToolCall): ExternalTranscript {
        val at = items.indexOfLast { it is ExternalItem.Tool && it.call.id == id }
        if (at < 0) return add({ ExternalItem.Tool(it, change(null)) }, "c")
        val old = items[at] as ExternalItem.Tool
        return copy(items = items.toMutableList().also { it[at] = old.copy(call = change(old.call)) })
    }

    /** What the reviewer said of the agent's question about tool call [id] ([ExternalItem.Tool.review]). */
    fun reviewed(id: String, audit: ReviewAudit): ExternalTranscript =
        copy(items = items.map { if (it is ExternalItem.Tool && it.call.id == id) it.copy(review = audit) else it })

    /** Tool calls still pending or running when the turn ended: marked failed, so no card spins forever. */
    fun settle(): ExternalTranscript = copy(
        items = items.map { i ->
            if (i is ExternalItem.Tool && (i.call.status == AcpToolStatus.PENDING || i.call.status == AcpToolStatus.IN_PROGRESS)) i.copy(call = i.call.copy(status = AcpToolStatus.FAILED)) else i
        },
        ended = true,
    )

    fun encode(): String = JSON.encodeToString(serializer(), this)

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = false }

        /** A stored transcript; an unreadable one (from a newer version) starts empty rather than failing. */
        fun decode(text: String): ExternalTranscript = read(text) ?: ExternalTranscript()

        /** A stored transcript, or null when it can't be read: whatever stores a transcript must never replace such a one. */
        fun read(text: String): ExternalTranscript? = runCatching { JSON.decodeFromString(serializer(), text) }.getOrNull()

        /**
         * Whether stored [text] is a transcript the user never wrote in. One that can't be read (from a newer version)
         * counts as written in: a chat is only turned back into Locus's while that's certain.
         */
        fun unwritten(text: String): Boolean =
            runCatching { JSON.decodeFromString(serializer(), text) }.map { t -> t.items.none { it is ExternalItem.User } }.getOrDefault(false)

        /** The title notes of stored transcript [text]; null when it can't be read. */
        fun titles(text: String): ExternalTitles? = runCatching { JSON.decodeFromString(serializer(), text) }.getOrNull()?.titles
    }
}

/**
 * How an agent chat's title came about (docs/design/external-agents.md, "Titles"). A title other than [auto] (and
 * the names Locus starts a chat with) is the user's own, and nothing replaces it.
 */
@Serializable
data class ExternalTitles(
    /** The title Locus last gave the chat by itself: the agent's, or one from the user's words. */
    val auto: String? = null,
    /** [auto] is the agent's own title: naming from the user's words no longer replaces it. */
    val fromAgent: Boolean = false,
    /** The user's title as the agent last stored it (session/set_title), so it's sent once. */
    val sent: String? = null,
    /** What the user had called the chat, when the agent stored that as something else ([sent]). */
    val typed: String? = null,
) {
    /**
     * What a chat called [title] is called once it's Locus's again: nothing the agent wrote stays. The user's own spelling
     * for the one the agent stored, [AgentTitles.NEW_CHAT] for one the agent gave, else [title].
     */
    fun givenBack(title: String): String = when {
        title == sent && typed != null -> typed
        fromAgent && title == auto -> AgentTitles.NEW_CHAT
        else -> title
    }
}

/** A full tool_call as a patch, so a repeated tool_call for a known id updates it. */
internal fun AcpToolCall.asPatch() = AcpToolCallPatch(id, title.ifEmpty { null }, kind, status, content, locations, input)

/** [kind]'s note at the end; one "picked up again" or "new session" note in a row says it all, so a second isn't added. */
internal fun ExternalTranscript.noted(kind: ExternalItem.Notice.Kind): ExternalTranscript {
    val repeat = kind in SESSION_NOTES && (items.lastOrNull() as? ExternalItem.Notice)?.let { it.kind == kind && it.detail == null } == true
    return if (repeat) this else notice(kind)
}

/** The note this chat goes on from, while [session] hasn't been given it ([ExternalItem.Handoff.told]). */
internal fun ExternalTranscript.untold(session: String?): String? =
    items.firstNotNullOfOrNull { (it as? ExternalItem.Handoff)?.takeIf { h -> h.from && h.told != session } }?.note

/** [session]'s agent has answered: it was given the note. */
internal fun ExternalTranscript.told(session: String?): ExternalTranscript =
    if (untold(session) == null) this else copy(items = items.map { if (it is ExternalItem.Handoff && it.from) it.copy(told = session) else it })

/** The chat went on elsewhere and nothing was sent here since (a message that wasn't doesn't count): its agent isn't started by itself. */
val ExternalTranscript.wentOn: Boolean get() = (items.lastOrNull { (it as? ExternalItem.User)?.notSent != true } as? ExternalItem.Handoff)?.from == false

/** Notes about the session itself, not said twice in a row ([noted]). */
private val SESSION_NOTES = setOf(ExternalItem.Notice.Kind.RESUMED, ExternalItem.Notice.Kind.NEW_SESSION)

/** The user's messages [keys] marked as not having reached the agent ([notSent]) or as sent. */
fun ExternalTranscript.markNotSent(keys: Collection<String>, notSent: Boolean): ExternalTranscript =
    if (keys.isEmpty()) this else copy(items = items.map { if (it is ExternalItem.User && it.key in keys) it.copy(notSent = notSent) else it })

/**
 * [history] (a replay) with the user's messages written while it loaded ([waiting], from this transcript's own
 * numbering) after it: the replay's keys move past [waiting]'s, so every key stays unique and the waiting messages
 * keep theirs (a queued message is known by its key).
 */
internal fun ExternalTranscript.thenWaiting(waiting: ExternalTranscript): ExternalTranscript {
    if (waiting.items.isEmpty()) return copy(titles = waiting.titles)
    val by = waiting.next
    return copy(items = items.map { it.renumbered(by) } + waiting.items, next = next + by, ended = false, usage = usage ?: waiting.usage, titles = waiting.titles)
}

/** This item with its key's number moved up by [by] ("a3" to "a5"); a key that isn't Locus's own form stays. */
private fun ExternalItem.renumbered(by: Int): ExternalItem {
    val prefix = key.takeWhile { !it.isDigit() }
    val n = key.substring(prefix.length).toIntOrNull() ?: return this
    val k = prefix + (n + by)
    return when (this) {
        is ExternalItem.User -> copy(key = k)
        is ExternalItem.Agent -> copy(key = k)
        is ExternalItem.Thought -> copy(key = k)
        is ExternalItem.Tool -> copy(key = k)
        is ExternalItem.Notice -> copy(key = k)
        is ExternalItem.Handoff -> copy(key = k)
    }
}

/** A call settled here (failed, or never finished) takes what the replay says of it; one that finished here keeps its own. */
internal fun ExternalItem.Tool.withReplayed(replayed: AcpToolCall): ExternalItem.Tool {
    val settledHere = call.status != AcpToolStatus.COMPLETED
    if (!settledHere || replayed.status == AcpToolStatus.PENDING || replayed.status == AcpToolStatus.IN_PROGRESS) return this
    return copy(call = call.copy(status = replayed.status, title = replayed.title.ifEmpty { call.title }, content = replayed.content.ifEmpty { call.content }))
}
