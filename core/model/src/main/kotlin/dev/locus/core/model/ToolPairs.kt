package dev.locus.core.model

/**
 * Which result answers which call (#521). A result answers the latest call before it with the same id that no
 * earlier result answered. Chats saved before call ids were unique reuse `call_1` in every step, so a lookup by id
 * alone gave every step's call the last step's result, and counted a later unanswered `call_1` as answered.
 */
object ToolPairs {
    /** The key of [callId] in the assistant message [messageId], as [results] has it. */
    fun key(messageId: String, callId: String): String = "$messageId\u0000$callId"

    /** Each answered call's result, by [key]. A result that answers no call before it is left out. */
    fun results(messages: List<Message>): Map<String, Part.ToolResult> {
        // Calls still waiting for a result, by id: the messages they're in, latest last.
        val open = HashMap<String, ArrayDeque<String>>()
        val out = HashMap<String, Part.ToolResult>()
        messages.forEach { m ->
            m.toolCalls.forEach { call -> open.getOrPut(call.id) { ArrayDeque() }.addLast(m.id) }
            m.toolResults.forEach { r ->
                val at = open[r.callId]?.removeLastOrNull() ?: return@forEach
                out[key(at, r.callId)] = r
            }
        }
        return out
    }

    /** The calls of [messages] no result answers, in order, with the message each is in. */
    fun unanswered(messages: List<Message>): List<Pair<Message, Part.ToolCall>> {
        val answered = results(messages)
        return messages.flatMap { m -> m.toolCalls.filter { key(m.id, it.id) !in answered }.map { m to it } }
    }
}
