package dev.locus.core.model

/**
 * A file glob, matched against a whole name or a whole `/`-separated path: `*` any text without `/`, `**` any text, a
 * `**` followed by `/` also no folder at all, `?` one character but `/`. Everything else is literal. Shared by the
 * project's rules ([ProjectRule]) and `.locusignore`.
 *
 * [matches] reads the text once and keeps every place in the pattern it may be at, so its time is at most the pattern's
 * length times the text's, whatever the pattern.
 */
class PathGlob(pattern: String) {
    /** The characters to match in order, and the negative codes below. */
    private val tokens: IntArray = parse(pattern)

    /** The fewest characters a match has. */
    private val least = tokens.count { it >= 0 || it == ONE }

    fun matches(text: String): Boolean {
        if (text.length < least) return false
        var at = BooleanArray(tokens.size + 1)
        at[0] = true
        skipEmpty(at)
        for (c in text.codePoints().toArray()) {
            val next = BooleanArray(at.size)
            for (i in tokens.indices) if (at[i]) step(i, c, next)
            skipEmpty(next)
            at = next
        }
        return at[tokens.size]
    }

    /** Where the pattern may be after [c] when it was at [i]. */
    private fun step(i: Int, c: Int, next: BooleanArray) {
        when (val token = tokens[i]) {
            ANY -> next[i] = true
            NAME -> if (c != SLASH) next[i] = true
            ONE -> if (c != SLASH) next[i + 1] = true
            INSIDE -> {
                next[i] = true
                if (c == SLASH) next[i + 1] = true
            }
            else -> if (c == token) next[i + 1] = true
        }
    }

    /** Stars match no text too. The places only move forward, so one pass reaches them all. */
    private fun skipEmpty(at: BooleanArray) {
        for (i in tokens.indices) if (at[i]) {
            when (tokens[i]) {
                ANY, NAME -> at[i + 1] = true
                FOLDERS -> {
                    at[i + 1] = true
                    at[i + 2] = true
                }
            }
        }
    }

    private companion object {
        const val SLASH = '/'.code

        /** `**`: any text. */
        const val ANY = -1

        /** `*`: any text within a name. */
        const val NAME = -2

        /** `?`. */
        const val ONE = -3

        /** `**` with a `/` after it, always followed by [INSIDE]: no folder, or on to [INSIDE]. */
        const val FOLDERS = -4

        /** Any text up to and with a `/`. */
        const val INSIDE = -5

        fun parse(pattern: String): IntArray {
            val out = mutableListOf<Int>()
            var i = 0
            while (i < pattern.length) {
                val c = pattern.codePointAt(i)
                i += when {
                    pattern.startsWith("**/", i) -> 3.also { if (out.lastOrNull() != INSIDE) out += listOf(FOLDERS, INSIDE) }
                    pattern.startsWith("**", i) -> 2.also { if (out.lastOrNull() != ANY) out += ANY }
                    else -> Character.charCount(c).also { out += if (c == '*'.code) NAME else if (c == '?'.code) ONE else c }
                }
            }
            return out.toIntArray()
        }
    }
}
