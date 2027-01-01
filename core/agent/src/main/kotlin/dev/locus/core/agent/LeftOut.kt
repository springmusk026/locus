package dev.locus.core.agent

import dev.locus.core.llm.leftOutReply
import dev.locus.core.llm.withoutBoundReasoning
import dev.locus.core.model.LeftOutMessages
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPairs

/**
 * What the user left out of a chat's context (docs/design/leave-out.md). Like [ColdClearing], a view of the transcript,
 * applied where a request's messages are built: the store and the chat stay as they are, and so does what the run
 * read from outside ([Taint] is always worked out from the whole transcript).
 *
 * Each left-out piece keeps its place with one fixed line, so roles still alternate, every call still has its
 * result, and the same transcript always sends the same bytes.
 */
object LeftOut {
    const val MESSAGE = "[The user took this message out of the conversation. Don't act on it or ask about it.]"
    const val REPLY = "[The user took this reply out of the conversation.]"
    const val RESULT = "[The user took this result out of the conversation. The call did run.]"

    /** [messages] as a request sends them with [out] left out; [messages] itself when nothing was ever left out. */
    fun view(messages: List<Message>, out: LeftOutMessages?): List<Message> {
        val touched = out?.touched.orEmpty().mapTo(HashSet(), LeftOutMessages::messageOf)
        val first = if (touched.isEmpty()) -1 else messages.indexOfFirst { it.id in touched }
        if (out == null || first < 0) return messages
        val results = results(messages, out.ids)
        return messages.mapIndexed { i, m ->
            when {
                m.role == Role.TOOL -> withoutResults(m, results)
                m.id in out.ids -> if (m.role == Role.USER) silent(m) else leftOutReply(m, REPLY)
                // Written before the latest change, after something it changed.
                m.role == Role.ASSISTANT && i > first && m.createdAt <= out.at -> withoutBoundReasoning(m)
                else -> m
            }
        }
    }

    /** [messages] without the user's messages in [out]: what they took back names no host and asks for nothing. */
    fun standing(messages: List<Message>, out: LeftOutMessages?): List<Message> =
        if (out == null || out.ids.isEmpty()) messages else messages.filterNot { it.role == Role.USER && it.id in out.ids }

    /** [messages] for a job that only reads them, such as a title or a draft: what is left out is gone, without a line in its place. */
    fun without(messages: List<Message>, out: LeftOutMessages?): List<Message> =
        view(messages, out).filterNot { it.id in out?.ids.orEmpty() && it.toolCalls.isEmpty() }

    /** Whether something changed since the last reply of [messages]: the size its usage tells isn't the next request's. */
    fun changedSinceReply(messages: List<Message>, out: LeftOutMessages?): Boolean =
        out != null && messages.lastOrNull { it.role == Role.ASSISTANT }?.let { it.createdAt <= out.at } == true

    /** The results in [messages] whose keys are in [ids]; a call id can come back in a later reply, so by the object, not by the id. */
    private fun results(messages: List<Message>, ids: Set<String>): List<Part.ToolResult> {
        val keys = messages.filter { it.role == Role.ASSISTANT }
            .flatMap { m -> m.toolCalls.filter { LeftOutMessages.step(m.id, it.id) in ids }.map { ToolPairs.key(m.id, it.id) } }
        if (keys.isEmpty()) return emptyList()
        val all = ToolPairs.results(messages)
        return keys.mapNotNull(all::get)
    }

    private fun withoutResults(m: Message, out: List<Part.ToolResult>): Message =
        if (m.parts.none { p -> out.any { it === p } }) m
        else m.copy(parts = m.parts.map { p -> if (p is Part.ToolResult && out.any { it === p }) p.copy(content = RESULT, images = emptyList()) else p })

    /** [m] without its words, files and quotes. What Locus said in it about files it put back stays: that is still true. */
    private fun silent(m: Message): Message = m.copy(parts = listOf(Part.Text(MESSAGE)) + m.parts.filter { it.saysWhatWasPutBack(m) })

    private fun Part.saysWhatWasPutBack(of: Message): Boolean =
        this is Part.Text && of.copy(parts = listOf(this)).let { ModeNote.undone(it) != null || ModeNote.isRewound(it) }
}
