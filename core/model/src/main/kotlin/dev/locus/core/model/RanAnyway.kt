package dev.locus.core.model

/**
 * The result of a call the safety reviewer blocked and the user ran themselves (Run anyway). The model's call was already
 * answered with the block and history is append-only, so the result is a [ModeNote.result] on a message of its own, not a
 * [Part.ToolResult]. What depends on a tool's result reads it back with [of].
 */
data class RanAnyway(
    /** The tool that ran; for a `call_tool`, the one it named. */
    val toolName: String,
    /** The model's call, as the chat has it. */
    val callId: String,
    val isError: Boolean,
    val content: String,
    /** The skill the call made active, named because a summary may have replaced the call. Notes stored before 2027 don't have it. */
    val skill: String? = null,
) {
    /** As the model reads it, for [ModeNote.result]. */
    fun note(): String = "$START$toolName call ($callId${skill?.let { ", skill “$it”" }.orEmpty()})$SAME${if (isError) FAILED else RESULT}\n$content$END"

    companion object {
        /** Opens the line above the result of a call run while the chat was idle; the rest of it is what the call does, in the agent's words. */
        const val LINE = "Run anyway: "

        private const val START = "[From Locus, not typed by the user] The user overrode the safety reviewer and ran your blocked "
        private const val SAME = " themselves, with the same arguments. "
        private const val FAILED = "It failed:"
        private const val RESULT = "Its result:"
        private const val END = "\nContinue the task from here."

        /** Only at the very start of a result, so text a tool returned can't pose as one. */
        private val HEAD = Regex("""^${Regex.escape(START)}(\S+) call \((.+?)(?:, skill “([^”]*)”)?\)${Regex.escape(SAME)}(?:$FAILED|$RESULT)\n""")

        /** The call whose result [message] carries; null for any other message. */
        fun of(message: Message): RanAnyway? =
            if (message.role != Role.USER) null else message.parts.firstNotNullOfOrNull { p -> (p as? Part.Text)?.text?.takeIf(ModeNote::isResult)?.let(::read) }

        /** What the chat shows for [message] in place of the user's words, when it is such a call run while the chat was idle; null otherwise. */
        fun lineOf(message: Message): String? = if (of(message) == null) null else message.plainText.ifBlank { null }

        /** What the call in [lineOf] does, without the words before it. */
        fun summaryOf(message: Message): String? = lineOf(message)?.removePrefix(LINE)

        private fun read(text: String): RanAnyway? {
            val note = text.trimStart().substringAfter('>')
            val head = HEAD.find(note) ?: return null
            val (tool, callId, skill) = head.destructured
            return RanAnyway(tool, callId, head.value.endsWith("$FAILED\n"), note.substring(head.range.last + 1).substringBeforeLast(END), skill.ifEmpty { null })
        }
    }
}
