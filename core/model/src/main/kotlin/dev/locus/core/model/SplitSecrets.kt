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
 * [values] also reads a text's JSON escapes ([JsonEscapes]), so a value is found as JSON writes it, escaped more than once too.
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

    /** What a pattern found in a text: what stands up to [keep] stays, and the rest, up to [end], goes. */
    class Found(val start: Int, val keep: Int, val end: Int)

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
                // Two halves with only invisible characters between them are one character now, which may be invisible too.
                val whole = HiddenText.joined(out)
                if (whole >= 0 && n == 1 && HiddenText.isInvisible(whole)) out.setLength(out.length - 2)
            }
            i += n
        }
        return Folded(out.toString(), from)
    }

    /**
     * [text] with each of [values] replaced by [label] where invisible characters split it, where the value holds
     * some and the text has it without them, or where the text writes it with JSON escapes; in a text where one of those
     * is found, those written plainly too. Values are compared [visible], the longest first, and a value inside a longer
     * one already replaced is left to it; one shorter than [minLength] once visible is skipped, as the caller skips
     * short values. Call it before the exact replacement, so a shorter value can't take the start of a longer split one.
     */
    fun values(text: String, values: Collection<String>, label: String, minLength: Int): String {
        val hidden = values.isNotEmpty() && (values.any(::hasInvisible) || hasInvisible(text))
        if (values.isEmpty() || !hidden && '\\' !in text) return text
        val wanted = values.map(::visible).filter { it.length >= minLength && it.isNotEmpty() }.distinct().sortedByDescending { it.length }
        val original = JsonEscapes(text)
        val escaped = generateSequence(original.read()) { it.read() }.take(MAX_LEVELS).flatMap { found(it, wanted) }.filter { it.escaped }.toList()
        val plain = if (hidden || escaped.isNotEmpty()) found(original, wanted) else emptyList()
        return replace(text, merged((plain + escaped).map { Span(it.start, it.end, label) }))
    }

    /** Where a value is in the original text; [escaped] when that is longer than the value because of its escapes. */
    private class Place(val start: Int, val end: Int, val escaped: Boolean)

    private fun found(layer: JsonEscapes, wanted: List<String>): List<Place> {
        val folded = if (hasInvisible(layer.text)) fold(layer.text) else null
        val searched = folded?.text ?: layer.text
        val taken = BitSet(searched.length)
        val places = mutableListOf<Place>()
        for (v in wanted) {
            var at = searched.indexOf(v)
            while (at >= 0) {
                val end = at + v.length
                // What is taken is at least as long as [v] (the longest go first), so an overlap covers one of its ends.
                val free = !taken[at] && !taken[end - 1]
                if (free) {
                    taken.set(at, end)
                    val from = folded?.start(at) ?: at
                    val to = folded?.end(end) ?: end
                    val start = layer.start(from)
                    val stop = layer.end(to - 1)
                    places += Place(start, stop, escaped = stop - start != to - from)
                }
                at = searched.indexOf(v, if (free) end else at + 1)
            }
        }
        return places
    }

    /** [spans] in order, those that overlap made one: the text as written and with its escapes read may hold different values. */
    private fun merged(spans: List<Span>): List<Span> {
        val out = mutableListOf<Span>()
        for (s in spans.sortedBy { it.start }) {
            val last = out.lastOrNull()
            if (last != null && s.start < last.end) out[out.size - 1] = Span(last.start, maxOf(last.end, s.end), last.with) else out += s
        }
        return out
    }

    /**
     * [text] with each match of [pattern] that invisible characters split replaced: the match's text up to the end of
     * group [keep] (0: none of it) stays as written, the rest becomes [replacement]. A match with nothing invisible
     * inside it is left to the caller's own replacement with the same pattern, which runs after this one (before, it
     * would replace the part ahead of the invisible character and leave the rest).
     */
    fun pattern(text: String, pattern: Regex, keep: Int, replacement: String): String = pattern(text, replacement) { matches(it, pattern, keep) }

    /**
     * Every match of [pattern] in [text], with what stands up to the end of group [keep] (0: none of it). One matcher finds
     * them all: `findAll` makes one per match, and on Android each copies the whole text.
     */
    fun matches(text: CharSequence, pattern: Regex, keep: Int): List<Found> {
        val matcher = pattern.toPattern().matcher(text)
        val found = mutableListOf<Found>()
        while (matcher.find()) {
            val kept = if (keep == 0) matcher.start() else matcher.end(keep)
            if (kept >= 0) found += Found(matcher.start(), kept, matcher.end())
        }
        return found
    }

    /** The same for what [find] finds in the copy without invisible characters: ranges in order that don't overlap. */
    fun pattern(text: String, replacement: String, find: (String) -> List<Found>): String {
        if (!hasInvisible(text)) return text
        val folded = fold(text)
        val spans = find(folded.text).filter { it.start < it.end && folded.split(it.start, it.end) }.map {
            // The kept part ends where its last character does; invisible characters after it go with the value.
            val start = if (it.keep == it.start) folded.start(it.keep) else folded.end(it.keep)
            Span(start, folded.end(it.end), replacement)
        }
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

    /** JSON in a JSON string in a JSON string…: how many times escapes are read. */
    private const val MAX_LEVELS = 4
}
