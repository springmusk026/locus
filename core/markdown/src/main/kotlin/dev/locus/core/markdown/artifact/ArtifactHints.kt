package dev.locus.core.markdown.artifact

/**
 * [html] with the `<link>` tags that only tell a browser what to get ready for (a lookup, a connection or a page it may
 * need later, [HINT]) turned into links of no kind: that word in the tag's `rel` becomes [NO_KIND]. A preview has no
 * network, so they have nothing to do in it. Preloads stay: they can name a `data:` URL, and the policy covers them.
 *
 * Nothing is taken out, so no new tag can come together from what is left, and a script that writes such a tag keeps
 * working. Every `<link` is looked at, in scripts and comments too: telling those apart takes a whole HTML parser.
 */
internal fun withoutHints(html: String): String {
    val edits = sortedMapOf<Int, Edit>()
    var at = html.indexOf(LINK, ignoreCase = true)
    while (at >= 0) {
        LinkTag(html, at + LINK.length).rel?.let { edits += editsIn(html, it) }
        at = html.indexOf(LINK, at + LINK.length, ignoreCase = true)
    }
    return buildString(html.length) {
        var from = 0
        edits.forEach { (start, edit) ->
            append(html, from, start).append(edit.text)
            from = edit.end
        }
        append(html, from, html.length)
    }
}

/** [text] in place of what is there up to [end]. */
private class Edit(val end: Int, val text: String)

/** By where they start, the changes that leave no hint in the `rel` value at [rel]. */
private fun editsIn(html: String, rel: IntRange): Map<Int, Edit> {
    val value = html.substring(rel)
    val hints = HINT.findAll(value).map { it.range to NO_KIND }
    // `pre&#99;onnect` is a hint too. With the & itself escaped it's a word no browser knows.
    val escapes = ESCAPE.findAll(value).map { it.range to "&amp;" }
    return (hints + escapes).associate { (range, text) -> rel.first + range.first to Edit(rel.first + range.last + 1, text) }
}

private const val LINK = "<link"
private const val NO_KIND = "none"
private const val SPACE = " \t\n\r\u000C"
private val HINT = Regex("(?<![^$SPACE])(?:dns-prefetch|preconnect|prefetch|prerender)(?![^$SPACE])", RegexOption.IGNORE_CASE)

/** An escaped letter or space in an attribute: only these names stand for either. */
private val ESCAPE = Regex("&(?=#|Tab;|NewLine;)")

/** The tag whose name ends at [start], read as a browser does up to its first `rel`, the one that counts. */
private class LinkTag(private val html: String, start: Int) {
    private var at = start

    /** Where the value of the tag's `rel` is, without its quotes. The tag itself may be unfinished. */
    var rel: IntRange? = null
        private set

    init {
        val named = at < html.length && html[at] in "$SPACE/"
        if (!named) at = html.length
        while (rel == null && at < html.length && html[at] != '>') if (html[at] in "$SPACE/") at++ else attribute()
    }

    private fun attribute() {
        val name = upTo(at + 1, "$SPACE/>=")
        val equals = past(at)
        if (equals < html.length && html[equals] == '=') {
            at = past(equals + 1)
            val value = value()
            if (html.substring(name).equals("rel", ignoreCase = true)) rel = value
        }
    }

    private fun value(): IntRange {
        val quote = html.getOrNull(at)?.takeIf { it == '"' || it == '\'' } ?: return upTo(at, "$SPACE>")
        at++
        return upTo(at, quote.toString()).also { if (at < html.length) at++ }
    }

    /** From the current place to the first of [stops] at or after [from], and moves there. */
    private fun upTo(from: Int, stops: String): IntRange {
        val start = at
        at = from
        while (at < html.length && html[at] !in stops) at++
        return start until at
    }

    private fun past(from: Int): Int {
        var i = from
        while (i < html.length && html[i] in SPACE) i++
        return i
    }
}
