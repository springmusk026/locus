package dev.locus.core.agent

/**
 * The addresses in text the user's reach-me channels render (Markdown, and Matrix's HTML made from it), for the
 * taint and disclosure rules (docs/design/taint.md, "Notification links"). Each form below is looked for over the
 * whole text, on its own, so one form never hides another: every Markdown link or image destination (`[text](…)`,
 * `![alt](…)`, empty ones too), link reference definition (in a quote or list item, over several lines),
 * `<…>` autolink, `href`/`src` value, and every bare web link read both ways a renderer may end it: at a space or
 * one of `<>"'()[]` ([Taint.URL]), and at a space or `<` (as GitHub-flavoured Markdown's autolinks do). Whatever a
 * destination holds counts: anything there that isn't a plain web address is "an address it chose".
 */
object TextLinks {
    /** What stands where a link was taken out: plain words, without brackets, that nothing around them can make a link. */
    const val REMOVED = "link removed"

    /** One address in a text, as written, and the span [replace] takes out for it. */
    data class Found(val address: String, val range: IntRange)

    /** A Markdown destination: `](`, then `<…>` or up to a space or `)`, and the `)` right after it, if there. */
    private val MARKDOWN = Regex("\\]\\(\\s*(<[^<>\\n]*>|[^\\s)]*)\\)?")

    /** A link reference definition: `[label]:` at a line's start (after quote or list markers), destination on the same line or the next. */
    private val REFERENCE = Regex(
        "^[ \\t]*(?:(?:>|[-*+]|\\d{1,9}[.)])[ \\t]*)*\\[[^\\]]+\\]:\\s*(<[^<>\\n]*>|\\S+)",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
    )

    /** An autolink: `<scheme:…>` or `<someone@host>`. */
    private val AUTOLINK = Regex("(<(?:[A-Za-z][A-Za-z0-9+.-]{1,31}:[^<>\\s]*|[^<>\\s@]+@[^<>\\s]+)>)")

    /** An HTML attribute that opens or loads an address. */
    private val ATTRIBUTE = Regex("\\b(?:href|src)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))", RegexOption.IGNORE_CASE)

    /** A bare web link read the long way: up to a space or `<`. */
    private val LONG_URL = Regex("https?://[^\\s<]+", RegexOption.IGNORE_CASE)

    /** Sentence punctuation after a bare link, which renderers leave out of it. */
    private const val TRAILING = ".,;:!?*_~"

    /** How often [replace] looks again at what it left; text still holding a link after that is replaced whole. */
    private const val MAX_PASSES = 5

    /** Every address in [text], in order of where it starts; one span may be found by several forms. */
    fun find(text: String): List<Found> = (
        MARKDOWN.findAll(text).map { m -> Found(unbracket(m.groupValues[1]), m.range.first + 1..m.range.last) } +
            REFERENCE.findAll(text).map { m -> Found(unbracket(m.groupValues[1]), m.range) } +
            AUTOLINK.findAll(text).map { m -> Found(unbracket(m.value), m.range) } +
            ATTRIBUTE.findAll(text).map { m -> Found(m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty(), m.range) } +
            bare(Taint.URL, text) + bare(LONG_URL, text)
        ).distinct().sortedBy { it.range.first }.toList()

    private fun bare(pattern: Regex, text: String) = pattern.findAll(text).map { m ->
        val link = trimEnd(m.value)
        Found(link, m.range.first until m.range.first + link.length)
    }

    /** Without trailing punctuation, nor a closing `)` that has no `(` in the link (as GitHub-flavoured Markdown reads it). */
    private fun trimEnd(found: String): String {
        var link = found.trimEnd(*TRAILING.toCharArray())
        while (link.endsWith(")") && link.count { it == ')' } > link.count { it == '(' }) link = link.dropLast(1).trimEnd(*TRAILING.toCharArray())
        return link
    }

    private fun unbracket(v: String) = if (v.startsWith("<") && v.endsWith(">")) v.substring(1, v.length - 1) else v

    /**
     * [text] with [REMOVED] in place of each address [held] says so for, then looked at again, since taking a link
     * out can join what was around it into a new one; after [MAX_PASSES] the whole text is [REMOVED].
     */
    fun replace(text: String, held: (String) -> Boolean): String {
        var current = text
        repeat(MAX_PASSES) {
            val spans = find(current).filter { held(it.address) }.map { it.range }
            if (spans.isEmpty()) return current
            current = takeOut(current, spans)
        }
        return if (find(current).any { held(it.address) }) REMOVED else current
    }

    /** [text] with each of [spans] (merged where they overlap) replaced by [REMOVED], a space before it unless there is one. */
    private fun takeOut(text: String, spans: List<IntRange>): String {
        val merged = mutableListOf<IntRange>()
        spans.sortedBy { it.first }.forEach { s ->
            val last = merged.lastOrNull()
            if (last != null && s.first <= last.last + 1) merged[merged.size - 1] = last.first..maxOf(last.last, s.last) else merged += s
        }
        val out = StringBuilder()
        var at = 0
        merged.forEach { span ->
            out.append(text, at, span.first)
            if (out.isNotEmpty() && !out.last().isWhitespace()) out.append(' ')
            out.append(REMOVED)
            at = span.last + 1
        }
        return out.append(text, at, text.length).toString()
    }
}
