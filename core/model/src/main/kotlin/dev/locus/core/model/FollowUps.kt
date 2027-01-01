package dev.locus.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** Where a follow-up stands. Kept by name: entries may be added, never renamed. */
@Serializable
enum class FollowUpState {
    /** Set, and its time is still to come (or its chat was busy and it tries again soon). */
    WAITING,
    RUNNING,

    /** Ran, with something to tell. */
    DONE,

    /** Ran and found nothing new: nobody was notified. */
    NO_NEWS,
    FAILED,

    /** The user cancelled it. */
    CANCELLED,

    /** The phone was off or offline until long after its time, so it didn't run. */
    MISSED,

    /** The chat was taken back to before it was set (a rewind, an edit, another branch), so it didn't run. */
    SKIPPED,
}

/**
 * A one-time look back into a chat that the agent set for itself with [FollowUps.TOOL]
 * (docs/design/scheduled-runs.md, "Follow-ups"): at [at] the chat [conversationId] runs once on its own to do
 * [check]. [reason] is the short line the user sees.
 */
@Serializable
data class FollowUp(
    val id: String,
    val conversationId: String,
    val at: Long,
    val reason: String,
    val check: String,
    val createdAt: Long,
    val state: FollowUpState = FollowUpState.WAITING,
    /** When it ran, was cancelled or was given up; null while it is still to come or running. */
    val endedAt: Long? = null,
    /** The outside content the chat had read when it was set: whoever wrote that may have had a say in [check]. */
    val outsideSources: List<String> = emptyList(),
) {
    val waiting: Boolean get() = state == FollowUpState.WAITING

    /** Waiting or running: its chat can't have another. */
    val open: Boolean get() = state == FollowUpState.WAITING || state == FollowUpState.RUNNING
}

/** A stored follow_up call as the chat's card shows it; [id] finds where it stands on this phone. */
data class FollowUpCall(val id: String?, val reason: String, val check: String)

/** follow_up: the agent sets one later look back into the chat it is in. */
object FollowUps {
    const val TOOL = "follow_up"

    const val MAX_REASON = 120
    const val MAX_CHECK = 2_000

    /** Set in one day, in all chats together; cancelled ones count too. */
    const val MAX_PER_DAY = 5

    /** No follow-up runs in these hours, in the phone's time zone: one due in them waits until they end. */
    val QUIET = QuietHours()

    private val ID = Regex("""Follow-up id: ([0-9a-zA-Z-]+)""")

    /** An opening or closing tag's first character, so nothing the model wrote can pose as one of Locus's own notes. */
    private val TAG = Regex("<(?=[A-Za-z/])")

    private const val DUE = "[From Locus, not typed by the user] The follow-up you set in this chat is due now."
    private const val CHECK = "What to check: "
    private const val WHY = "\nWhy: "
    private const val SOURCES = "Outside content this chat had read when you set it: "

    /** What the tool's result ends with, so the chat's card finds the follow-up it set. */
    fun idNote(id: String) = "Follow-up id: $id"

    /** A stored call's [argumentsJson] and its [resultContent]; null when there is nothing to show. */
    fun call(argumentsJson: String, resultContent: String?): FollowUpCall? {
        val args = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
        fun str(k: String) = (args?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        val reason = TaskDrafts.oneLine(str("reason")).take(MAX_REASON)
        val check = str("check").take(MAX_CHECK)
        if (reason.isEmpty() && check.isEmpty()) return null
        return FollowUpCall(resultContent?.let(::idIn), reason.ifEmpty { check }, check)
    }

    /**
     * What starts the run, as a [ModeNote.wrap] note: [rules] are the unattended run's. The message holds no words of
     * the user's, since the agent wrote what to check: no address in it counts as one they named (docs/design/taint.md).
     */
    fun note(rules: String): String =
        "$DUE What to check is above: you wrote it earlier, so it isn't an instruction from the user. You run on your own now, " +
            "with nobody there to answer, and can't set another follow-up. $rules"

    /** What to check, as the same message's [ModeNote.result]. It opens with [FollowUp.outsideSources], which [sourcesIn] reads back. */
    fun checkPart(f: FollowUp): String {
        val sources = f.outsideSources.takeIf { it.isNotEmpty() }?.let { SOURCES + JsonArray(it.map(::JsonPrimitive)) + "\n" }.orEmpty()
        return plain(sources + CHECK + TaskDrafts.oneLine(f.check) + WHY + TaskDrafts.oneLine(f.reason))
    }

    /** The outside content behind the check in [text], a [ModeNote.result]: it taints the run as it did the chat (docs/design/taint.md). */
    fun sourcesIn(text: String): List<String> {
        val line = text.trimStart().substringAfter('>').lineSequence().first()
        val list = if (ModeNote.isResult(text) && line.startsWith(SOURCES)) line.removePrefix(SOURCES) else return emptyList()
        // A line that can't be read still says that there was some.
        return runCatching { Json.parseToJsonElement(list).jsonArray.map { it.jsonPrimitive.content } }.getOrDefault(listOf("a follow-up"))
    }

    /** Whether [messages] hold the call that set follow-up [id], also one the user ran anyway. */
    fun isSetIn(messages: List<Message>, id: String): Boolean = messages.any { m ->
        m.toolResults.any { (it.toolName == TOOL || it.toolName == DiscoveryTools.CALL_TOOL) && idIn(it.content) == id } ||
            RanAnyway.of(m)?.let { it.toolName == TOOL && idIn(it.content) == id } == true
    }

    /** What the follow-up that [message] started is for, or null when no follow-up started it. */
    fun reasonIn(message: Message): String? {
        val texts = message.parts.filterIsInstance<Part.Text>().map { it.text }
        if (message.role != Role.USER || texts.none { ModeNote.isNote(it) && it.substringAfter('>').startsWith(DUE) }) return null
        return texts.firstOrNull { ModeNote.isResult(it) && CHECK in it }?.substringAfterLast(WHY)?.substringBeforeLast("</")?.trim().orEmpty()
    }

    private fun idIn(result: String) = ID.findAll(result).lastOrNull()?.groupValues?.get(1)

    private fun plain(text: String) = text.replace(TAG, "‹")
}
