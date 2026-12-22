package dev.locus.core.model

import java.util.BitSet

/**
 * Finds secrets split by characters a person can't see (#836): `fake-va<U+200B>lue` isn't the vault's `fake-value`
 * to an exact match, but it is once [HiddenText] drops the U+200B, or to a model that skips it. Each scrubber also
 * runs this: it matches on a copy with every invisible character removed
 * ([HiddenText.isInvisible], joiners and selectors too, since a joiner [HiddenText.strip] keeps between two non-ASCII
 * letters still splits a value), maps each match back to the original text and replaces that range there, before the
 * scrubber's own exact pass (which would otherwise take the part ahead of the invisible character only). Every
 * other character stays as it was, so command output, files the model edits by exact match, Persian with ZWNJ,
 * Indic ZWJ, emoji sequences and flags read exactly as before. Text without an invisible character (and values
 * without one) is returned at once, unchanged; otherwise each call is one pass to copy plus the match itself.
 * See docs/design/taint.md, "Hidden characters".
 */
object SplitSecrets {
    /** [text] without its invisible characters, and where each of its chars is in [text]. */
    private class Folded(val text: String, private val from: IntArray) {
        fun start(i: Int): Int = from[i]

        fun end(i: Int): Int = from[i - 1] + 1

        /** Whether invisible characters were removed between folded [start] and [end]. */
        fun split(start: Int, end: Int): Boolean = end(end) - start(start) != end - start
    }

    /** A range of the original text and what replaces it. */
    private class Span(val start: Int, val end: Int, val with: String)

    /** Whether [text] has a character [fold] would remove. Cheap: only characters at U+00AD and above are looked at. */
    fun hasInvisible(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.code >= SOFT_HYPHEN) {
                val cp = text.codePointAt(i)
                if (HiddenText.isInvisible(cp)) return true
                i += Character.charCount(cp)
            } else {
                i++
            }
        }
        return false
    }

    /** [text] with every invisible character removed: how a value is compared. Whole code points, so pairs stay whole. */
    fun visible(text: String): String = if (!hasInvisible(text)) text else fold(text).text

    private fun fold(text: String): Folded {
        val out = StringBuilder(text.length)
        val from = IntArray(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val n = Character.charCount(cp)
            if (!HiddenText.isInvisible(cp)) {
                for (k in 0 until n) from[out.length + k] = i + k
                out.appendCodePoint(cp)
            }
            i += n
        }
        return Folded(out.toString(), from)
    }

    /**
     * [text] with each of [values] replaced by [label] where invisible characters split it, or where the value holds
     * some and the text has it without them; when the text has invisible characters, unsplit ones too. Values are
     * compared [visible], the longest first, and a value inside a longer one already replaced is left to it; one shorter
     * than [minLength] once visible is skipped, as the caller skips short values. Call it before the exact replacement,
     * so a shorter value can't take the start of a longer split one.
     */
    fun values(text: String, values: Collection<String>, label: String, minLength: Int): String {
        val searched = values.isNotEmpty() && (values.any(::hasInvisible) || hasInvisible(text))
        val wanted = if (!searched) emptyList() else values.map(::visible).filter { it.length >= minLength }.distinct().sortedByDescending { it.length }
        if (wanted.isEmpty()) return text
        val folded = fold(text)
        val taken = BitSet(folded.text.length)
        val spans = mutableListOf<Span>()
        for (v in wanted) {
            var at = folded.text.indexOf(v)
            while (at >= 0) {
                val end = at + v.length
                // What is taken is at least as long as [v] (the longest go first), so an overlap covers one of its ends.
                val free = !taken[at] && !taken[end - 1]
                if (free) {
                    taken.set(at, end)
                    spans += Span(folded.start(at), folded.end(end), label)
                }
                at = folded.text.indexOf(v, if (free) end else at + 1)
            }
        }
        return replace(text, spans)
    }

    /**
     * [text] with each match of [pattern] that invisible characters split replaced: the match's text up to the end of
     * group [keep] (0: none of it) stays as written, the rest becomes [replacement]. A match with nothing invisible
     * inside it is left to the caller's own replacement with the same pattern, which runs after this one (before, it
     * would replace the part ahead of the invisible character and leave the rest).
     */
    fun pattern(text: String, pattern: Regex, keep: Int, replacement: String): String {
        if (!hasInvisible(text)) return text
        val folded = fold(text)
        val spans = pattern.findAll(folded.text).mapNotNull { m ->
            val end = m.range.last + 1
            if (m.range.isEmpty() || !folded.split(m.range.first, end)) return@mapNotNull null
            val from = if (keep == 0) m.range.first else m.groups[keep]?.range?.let { it.last + 1 } ?: return@mapNotNull null
            // The kept part ends where its last character does; invisible characters after it go with the value.
            val start = if (from == m.range.first) folded.start(from) else folded.end(from)
            Span(start, folded.end(end), replacement)
        }.toList()
        return replace(text, spans)
    }

    private fun replace(text: String, spans: List<Span>): String {
        if (spans.isEmpty()) return text
        val out = StringBuilder(text.length)
        var at = 0
        for (s in spans.sortedBy { it.start }) {
            out.append(text, at, s.start).append(s.with)
            at = s.end
        }
        return out.append(text, at, text.length).toString()
    }

    private const val SOFT_HYPHEN = 0xAD
}
