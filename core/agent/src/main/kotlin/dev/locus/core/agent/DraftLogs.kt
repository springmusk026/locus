package dev.locus.core.agent

/**
 * What a program printed in a "Fix with …" draft (docs/design/fix-with-agent.md). The user sends the draft as their message,
 * but the log in it isn't their words: it asks for nothing, and the sites in it aren't ones they named.
 */
object DraftLogs {
    /** What the draft marks its log's code block with, and by which it is known again: nobody has to type it. */
    const val OUTPUT = "text"

    private val FENCE = Regex("^ {0,3}(`{3,})([^`]*)$")

    /** [message] without its code blocks when one of them is a draft's log, else as it is. A block that isn't closed goes to the end. */
    fun without(message: String): String {
        var fence: String? = null
        var logs = false
        val kept = message.lines().filter { line ->
            val (ticks, tag) = FENCE.matchEntire(line.trimEnd())?.destructured ?: return@filter fence == null
            val open = fence
            when {
                open == null -> {
                    fence = ticks
                    logs = logs || tag.trim() == OUTPUT
                }
                ticks.length >= open.length && tag.isBlank() -> fence = null
            }
            false
        }
        return if (logs) kept.joinToString("\n") else message
    }
}
