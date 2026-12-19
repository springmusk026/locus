package dev.locus.core.data.tasks

import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome

/**
 * The marker a run of a task that notifies "When there's news" ends its summary with when it found nothing to tell
 * (docs/design/scheduled-runs.md, "Notify"). A marker in the answer rather than a tool: the tool list stays fixed per chat.
 */
object NoNews {
    const val MARKER = "NO_NEWS"

    /** An answer split into whether it said "no news" and the text to record. */
    data class Reply(val noNews: Boolean, val text: String)

    /**
     * [answer] as the run's reply. It has no news only when its last non-blank line, without surrounding Markdown
     * `*`, `_` or backticks and a trailing '.', is [MARKER] in any case. Then [Reply.text] is the answer without that
     * line ("No news." if nothing else is left). Anything else, a missing or misplaced marker or an empty answer, is news
     * with the text unchanged: when unsure, notify.
     */
    fun parse(answer: String): Reply {
        val lines = answer.lines()
        val last = lines.indexOfLast { it.isNotBlank() }
        if (last < 0 || !isMarker(lines[last])) return Reply(noNews = false, text = answer)
        val text = lines.take(last).joinToString("\n").trim()
        return Reply(noNews = true, text = text.ifEmpty { NO_NEWS_TEXT })
    }

    private fun isMarker(line: String): Boolean {
        val bare = line.trim().trim('*', '_', '`').removeSuffix(".").trim('*', '_', '`').trim()
        return bare.equals(MARKER, ignoreCase = true)
    }

    /** What a run that said only the marker records. */
    const val NO_NEWS_TEXT = "No news."
}

/**
 * Whether a finished run notifies (and goes to the reach-me channels). Anything but a finished run (a failure, a stop, an
 * approval parked, the time limit) and any run that [proposed] something always does; a finished one follows [mode]:
 * [TaskNotify.ALWAYS] yes, [TaskNotify.NEWS] unless it said [noNews], [TaskNotify.PROBLEMS] no.
 */
fun shouldNotify(mode: TaskNotify, outcome: TaskRunOutcome, noNews: Boolean, proposed: Boolean): Boolean = when {
    outcome != TaskRunOutcome.DONE -> true
    proposed -> true
    else -> when (mode) {
        TaskNotify.ALWAYS -> true
        TaskNotify.NEWS -> !noNews
        TaskNotify.PROBLEMS -> false
    }
}
