package dev.locus.core.data.history

import dev.locus.core.model.Role

/**
 * `chat_history_read`'s `query`: finds the entries of one chat that hold its words, in any order and case, as parts
 * of words too (so Chinese, which has no spaces between words, is found). Entries with all the words match; when no
 * entry has them all, those with the most of them do, and the answer says so.
 */
internal class ChatQuery private constructor(private val words: List<String>) {
    /** One entry of a chat as `chat_history_read` shows it, already scrubbed: nothing here may see a secret, since it cuts. */
    class Entry(val number: Int, role: Role, shown: String) {
        val who = when (role) {
            Role.USER -> "User"
            Role.ASSISTANT -> "You"
            Role.TOOL -> "Tool output"
        }

        /** The entry without the "#3 User: " its lines start with, which would match a query for "user" everywhere. */
        val text = shown.replace(Regex("(?m)^#$number (?:User: |User |You: | {2})"), "")
    }

    /**
     * The matches among [entries] from entry [from] on, oldest first: at most [MAX_MATCHES], and no more than fit in
     * [max] characters (but always one). Says how many are left and how to get them.
     */
    fun find(entries: List<Entry>, from: Int, max: Int): String {
        val held = entries.associateWith { e -> words.count { e.text.contains(it, ignoreCase = true) } }
        val most = held.values.maxOrNull() ?: 0
        val matches = entries.filter { held[it] == most && it.number >= from }
        return when {
            most == 0 -> "(no entry mentions this)"
            matches.isEmpty() -> "(no entry from #$from on mentions this; earlier ones do)"
            else -> (if (most < words.size) "No entry has all ${words.size} words; these have $most of them. " else "") + list(matches, max)
        }
    }

    private fun list(matches: List<Entry>, max: Int): String {
        val shown = mutableListOf<String>()
        var room = max
        for (e in matches.take(MAX_MATCHES)) {
            val line = "#${e.number} ${e.who}: ${snippet(e.text)}"
            if (shown.isNotEmpty() && line.length > room) break
            shown += line
            room -= line.length + 1
        }
        val more = matches.drop(shown.size).firstOrNull()?.let {
            "\n…(${matches.size - shown.size} more match: use the same query with offset ${it.number})"
        }
        return "Matching entries (to read one and what follows it, use its number as offset, without query):\n" +
            shown.joinToString("\n") + (more ?: "\n(end of matches)")
    }

    /** The part of [text] around the place where most of the words are close together, on one line. */
    private fun snippet(text: String): String {
        val starts = words.map { text.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.map { (it - BEFORE).coerceAtLeast(0) }
        fun window(start: Int) = text.substring(start, (start + SNIPPET).coerceAtMost(text.length))
        val best = starts.maxBy { start -> words.count { window(start).contains(it, ignoreCase = true) } }
        // Never between the two halves of a surrogate pair.
        val from = if (best > 0 && text[best].isLowSurrogate()) best + 1 else best
        val end = (best + SNIPPET).coerceAtMost(text.length)
        val to = if (end < text.length && text[end].isLowSurrogate()) end - 1 else end
        return (if (from > 0) "…" else "") + text.substring(from, to).replace(BLANKS, " ").trim() + (if (to < text.length) "…" else "")
    }

    companion object {
        const val MAX_MATCHES = 10

        /** A match with what surrounds it, in characters, and how much of that comes before it. */
        const val SNIPPET = 400
        const val BEFORE = 120

        private const val MAX_WORDS = 12
        private val BLANKS = Regex("\\s+")

        /** The query in [text]; null when it holds no word, which reads the chat as without one. */
        fun of(text: String?): ChatQuery? = text.orEmpty().split(BLANKS)
            .map { it.trim('"', '\'', '“', '”', '«', '»', ',') }.filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }.take(MAX_WORDS)
            .takeIf { it.isNotEmpty() }?.let(::ChatQuery)
    }
}
