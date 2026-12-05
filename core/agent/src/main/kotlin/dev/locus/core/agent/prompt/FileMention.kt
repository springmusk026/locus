package dev.locus.core.agent.prompt

import java.text.Normalizer
import java.util.Locale

/**
 * The composer's `@` (docs/design/saved-prompts.md, "@ mentions"): a word that starts with `@` at the
 * start of the box or after a space or line break, with the cursor in it, is a search for a file.
 * `me@example.com` isn't one (the `@` follows a letter), and a space ends it, so the list never stays
 * open over a sentence.
 *
 * [start] is the `@`'s index and [end] the end of the word (the cursor may be inside it); picking a
 * file replaces `start until end`. [query] is what's typed between the `@` and the cursor.
 */
data class MentionQuery(val start: Int, val end: Int, val query: String) {
    companion object {
        /** Longest search kept open: a longer word is text, not a path being typed. */
        const val MAX_QUERY = 120

        /** The `@` search at [cursor] in [text], or null when the cursor isn't in one. */
        fun of(text: String, cursor: Int): MentionQuery? {
            if (cursor !in 0..text.length) return null
            var start = cursor
            while (start > 0 && !text[start - 1].isWhitespace()) start--
            var end = cursor
            while (end < text.length && !text[end].isWhitespace()) end++
            // The cursor must be after the `@`, not just before it.
            val query = if (start < cursor && text[start] == '@') text.substring(start + 1, cursor) else null
            return query?.takeIf { q -> q.length <= MAX_QUERY && q.none { it == '@' || it == '`' } }?.let { MentionQuery(start, end, it) }
        }

        /** The path as it goes in the box: in backticks, so the model reads it as a path. */
        fun quoted(path: String): String = if ('`' in path) "`` $path ``" else "`$path`"

        /**
         * [text] with the mention at [mention] replaced by [path], and where the cursor goes: after the
         * path and one space (a space already there is kept rather than doubled).
         */
        fun insert(text: String, mention: MentionQuery, path: String): Pair<String, Int> {
            val before = text.substring(0, mention.start)
            val after = text.substring(mention.end)
            val inserted = quoted(path) + if (after.startsWith(" ") || after.startsWith("\n")) "" else " "
            val cursor = before.length + inserted.length + if (after.startsWith(" ")) 1 else 0
            return (before + inserted + after) to cursor
        }
    }
}

/**
 * Finding a file by what's typed after `@`: fuzzy, so `chkretry` finds `src/checkout/retry.ts`. Best
 * first: a file name that starts with the query, then one that contains it, then a path that contains
 * it, then a path holding its letters in order (closest together first). Ties go to the shallower,
 * shorter path. Case and accents are ignored. A query with a `/` is matched against the whole path.
 */
object FileMentionSearch {
    /** Up to [limit] of [paths] matching [query], best first; a blank query keeps [paths]' order. */
    fun rank(paths: List<String>, query: String, limit: Int): List<String> {
        val q = fold(query.trim())
        if (q.isEmpty()) return paths.take(limit)
        val pathOnly = '/' in q
        return paths.mapNotNull { p ->
            val path = fold(p)
            val name = path.substringAfterLast('/')
            val tier = when {
                !pathOnly && name.startsWith(q) -> 0
                !pathOnly && name.contains(q) -> 1
                path.contains(q) -> 2
                else -> return@mapNotNull spread(path, q)?.let { Scored(p, TIER_FUZZY, it) }
            }
            Scored(p, tier, 0)
        }.sortedWith(compareBy<Scored> { it.tier }.thenBy { it.spread }.thenBy { it.path.count { c -> c == '/' } }.thenBy { it.path.length }.thenBy { it.path })
            .take(limit)
            .map { it.path }
    }

    private class Scored(val path: String, val tier: Int, val spread: Int)

    private const val TIER_FUZZY = 3

    /** How far apart [q]'s letters lie in [path], matched in order; null when they aren't all there. */
    private fun spread(path: String, q: String): Int? {
        var best: Int? = null
        // Each place the first letter appears may start a tighter match; paths are short, so trying them all is cheap.
        var from = path.indexOf(q[0])
        while (from >= 0) {
            var at = from
            var ok = true
            for (i in 1 until q.length) {
                at = path.indexOf(q[i], at + 1)
                if (at < 0) { ok = false; break }
            }
            if (!ok) break
            val span = at - from
            if (best == null || span < best) best = span
            from = path.indexOf(q[0], from + 1)
        }
        return best
    }

    private val MARKS = Regex("\\p{M}+")

    private fun fold(s: String): String = MARKS.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase(Locale.ROOT)
}
