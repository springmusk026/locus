package dev.locus.core.data.history

import dev.locus.core.model.Role
import java.text.Normalizer

/**
 * `chat_history_read`'s `query`: finds the entries of one chat that hold its words, in any order, whatever their case
 * and accents, as parts of words too (so Chinese, which has no spaces between words, is found). Entries with all the
 * words match; when no entry has them all, those with the most of them do, and the answer says so.
 */
internal class ChatQuery private constructor(private val words: List<String>, private val leftOut: Int) {
    /** One entry of a chat as `chat_history_read` shows it, already scrubbed: nothing here may see a secret, since it cuts. */
    class Entry(private val number: Int, role: Role, private val shown: String) {
        private val who = when (role) {
            Role.USER -> "User"
            Role.ASSISTANT -> "You"
            Role.TOOL -> "Tool output"
        }

        val label get() = "#$number $who"

        /** The entry without the "#3 User: " its lines start with, which would match a query for "user" everywhere. */
        val text: String by lazy(LazyThreadSafetyMode.NONE) { shown.replace(Regex("(?m)^#$number (?:User: |User |You: | {2})"), "") }
    }

    /**
     * The matches among a chat's [total] entries from entry [from] on, oldest first: at most [MAX_MATCHES], and no more
     * than fit in [max] characters (but always one). Says how many are left and how to get them. [entry] is asked for one
     * at a time and not kept, so a long chat isn't held a second time. [withResults]: they hold tool output, which
     * reading a match has to ask for as well.
     */
    fun find(total: Int, from: Int, max: Int, withResults: Boolean, entry: (Int) -> Entry?): String {
        val held = IntArray(total) { i -> entry(i)?.let { fold(it.text) }?.let { text -> words.count { it in text } } ?: 0 }
        val most = held.maxOrNull() ?: 0
        val matches = held.indices.filter { held[it] == most && it >= from }
        val answer = when {
            most == 0 -> "(no entry has these exact words; try fewer, shorter or other ones)"
            matches.isEmpty() -> "(no entry from #$from on mentions this; earlier ones do)"
            else -> (if (most < words.size) "No entry has all ${words.size} words; these have $most of them. " else "") + list(matches, max, if (withResults) " with include_tool_results" else "", entry)
        }
        return if (leftOut > 0) "Only the first ${words.size} words were looked for. $answer" else answer
    }

    private fun list(matches: List<Int>, max: Int, reading: String, entry: (Int) -> Entry?): String {
        val shown = mutableListOf<String>()
        var room = max
        for (e in matches.take(MAX_MATCHES).mapNotNull(entry)) {
            val line = "${e.label}: ${snippet(e.text, max)}"
            if (shown.isNotEmpty() && line.length > room) break
            shown += line
            room -= line.length + 1
        }
        val more = matches.drop(shown.size).firstOrNull()?.let {
            "\n…(${matches.size - shown.size} more match: use the same query with offset $it)"
        }
        return "Matching entries (to read one and what follows it, use its number as offset$reading, without query):\n" +
            shown.joinToString("\n") + (more ?: "\n(end of matches)")
    }

    /**
     * The part of [text] around the place where most of the words are close together, on one line. Where reading the entry
     * [max] characters at a time wouldn't get to it at once, it says where to start.
     */
    private fun snippet(text: String, max: Int): String {
        val folded = fold(text)
        val starts = words.mapNotNull { origin(text, folded.indexOf(it)) }.map { (it - BEFORE).coerceAtLeast(0) }
        val best = starts.maxBy { start -> fold(text.substring(start, (start + SNIPPET).coerceAtMost(text.length))).let { part -> words.count { it in part } } }
        // Never between the two halves of a surrogate pair.
        val from = if (best > 0 && text[best].isLowSurrogate()) best + 1 else best
        val end = (best + SNIPPET).coerceAtMost(text.length)
        val to = if (end < text.length && text[end].isLowSurrogate()) end - 1 else end
        return (if (from > 0) "…" else "") + text.substring(from, to).replace(BLANKS, " ").trim() + (if (to < text.length) "…" else "") +
            // The entry as it's read also has its labels, so this place comes a little before the match there, never after it.
            (if (to > max) " (to read this part: entry_offset $from)" else "")
    }

    /** Where in [text] the character is that became the one at [index] of [fold]ed text; null for no place. */
    private fun origin(text: String, index: Int): Int? {
        var left = index
        var i = 0
        while (index >= 0 && i < text.length) {
            val size = Character.charCount(text.codePointAt(i))
            left -= fold(text.substring(i, i + size)).length
            if (left < 0) break
            i += size
        }
        return i.takeIf { index >= 0 }
    }

    companion object {
        const val MAX_MATCHES = 10

        /** A match with what surrounds it, in characters, and how much of that comes before it. */
        const val SNIPPET = 400
        const val BEFORE = 120

        const val MAX_WORDS = 12

        private const val FIRST_NON_ASCII = '\u0080'
        private val BLANKS = Regex("\\s+")
        private val MARKS = Regex("\\p{M}+")

        /** What separates words: blanks, and the punctuation of scripts that write no blank after it. */
        private val BREAKS = Regex("[\\s、。，！？；：「」『』（）《》【】]+")

        /** What a word loses at its ends. What's inside stays ("5.4", "a@b.c"), and so do signs that mean something ("C++", "$5"). */
        private const val EDGES = "\"'“”‘’«»‹›„,;:!?¿¡()[]{}…،؛؟"

        /** Lower case without accents and Arabic vowel marks, character by character, so a part of a text folds as the text does. */
        private fun fold(text: String): String {
            if (text.all { it < FIRST_NON_ASCII }) return text.lowercase()
            val plain = MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "")
            return String(CharArray(plain.length) { i ->
                when (val c = plain[i].lowercaseChar()) {
                    'ς' -> 'σ'
                    '’' -> '\''
                    else -> c
                }
            })
        }

        /** The query in [text]; null when it holds no word, which reads the chat as without one. */
        fun of(text: String?): ChatQuery? {
            val words = text.orEmpty().split(BREAKS).map { fold(it.trim { c -> c in EDGES }.removeSuffix(".")) }.filter { it.isNotEmpty() }.distinct()
            return if (words.isEmpty()) null else ChatQuery(words.take(MAX_WORDS), leftOut = (words.size - MAX_WORDS).coerceAtLeast(0))
        }
    }
}
