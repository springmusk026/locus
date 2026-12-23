package dev.locus.core.data.backup

/**
 * A cheap look at JSON text before it is parsed (#847): how deep it nests, and whether an object repeats a member (a
 * parser keeps only one, so the others would go unread). One pass over the characters, strings skipped, no tree built,
 * so text of any depth costs no stack.
 */
internal object JsonScan {
    /** Deeper than this, JSON isn't walked as JSON: the cleaning reads it as text ([BackupJson]). */
    const val MAX_DEPTH = 100

    /** Whether [value] starts, after spaces, like a JSON object or list. */
    fun looksLikeJson(value: String): Boolean = value.firstOrNull { !it.isWhitespace() }.let { it == '{' || it == '[' }

    /** Whether [text] nests objects and lists more than [MAX_DEPTH] levels. */
    fun tooDeep(text: String): Boolean {
        var depth = 0
        var i = 0
        var deep = false
        while (!deep && i < text.length) {
            when (text[i]) {
                '"' -> i = stringEnd(text, i)
                '{', '[' -> deep = ++depth > MAX_DEPTH
                '}', ']' -> depth--
            }
            i++
        }
        return deep
    }

    /** Whether an object in [text] (JSON no deeper than [MAX_DEPTH]) has the same member name twice. */
    fun duplicates(text: String): Boolean {
        val objects = ArrayDeque<MutableSet<String>?>()
        var i = 0
        var found = false
        while (!found && i < text.length) {
            when (text[i]) {
                '{' -> objects.addLast(mutableSetOf())
                '[' -> objects.addLast(null)
                '}', ']' -> objects.removeLastOrNull()
                '"' -> {
                    val end = stringEnd(text, i)
                    val members = objects.lastOrNull()
                    if (members != null && nextIsColon(text, end + 1)) found = !members.add(text.substring(i + 1, end))
                    i = end
                }
            }
            i++
        }
        return found
    }

    /** The index of the quote that closes the string opening at [start]. */
    private fun stringEnd(text: String, start: Int): Int {
        var i = start + 1
        while (i < text.length && text[i] != '"') i += if (text[i] == '\\') 2 else 1
        return i
    }

    private fun nextIsColon(text: String, from: Int): Boolean {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        return i < text.length && text[i] == ':'
    }
}
