package dev.locus.core.model

/**
 * Markdown as plain text, for places that show or read text without rendering it: notifications ([of]), and read aloud
 * (feature/chat `SpeechText`, which says code, tables and links in words of its own and shares the marks here). Pure.
 */
object PlainMarkdown {
    /**
     * [markdown] without its marks, at most [max] characters (then "…"): headings, quotes and emphasis as their words,
     * list items behind "•", links as their text, a table's cells behind each other, code as written without its fence.
     * One line break between lines, and no thinking.
     */
    fun of(markdown: String, max: Int): String {
        val out = mutableListOf<String>()
        var fence: String? = null
        var length = 0
        var more = false
        // Line by line until there's enough, so marks and long addresses don't use up [max], nor a long report the time.
        val lines = markdown.replace(THINK, " ").lineSequence().iterator()
        while (lines.hasNext() && length <= max) {
            val whole = lines.next()
            val limit = minOf(max * READ_FACTOR, LINE_CHARS)
            // Code is only cut: what looks like a link there is what it says.
            val (line, short) = if (fence == null) head(whole, limit) else whole.take(limit) to (whole.length > limit)
            more = more || short
            val before = out.size
            val trimmed = line.trim()
            val open = fence
            when {
                open != null -> if (trimmed.startsWith(open)) fence = null else out += line.trimEnd()
                else -> {
                    fence = FENCE.matchEntire(trimmed)?.groupValues?.get(1)
                    if (fence == null) out += plainLine(trimmed)
                }
            }
            length += out.drop(before).filter { it.isNotBlank() }.sumOf { it.length + 1 }
        }
        more = more || lines.asSequence().any { it.isNotBlank() }
        return cut(out.filter { it.isNotBlank() }.joinToString("\n").trim(), max, more)
    }

    /**
     * The start of a [line] that may be very long, and whether more of it was left out. Never through a link: one cut in its
     * address is its text, as half of one would show its marks.
     */
    private fun head(line: String, max: Int): Pair<String, Boolean> {
        val read = withoutData(line, max)
        if (read.length <= max) return read to false
        return read.take(max).replace(HALF_LINK) { m -> if (']' in m.value) m.groupValues[1] else "" } to true
    }

    /**
     * [line] until there's more than [max] characters of it, its links to a picture or file written into the link itself
     * (`data:`, often longer than the whole reply) without that address: only their text says anything. Not in backticks.
     * One pass, whatever the line holds.
     */
    private fun withoutData(line: String, max: Int): String {
        val read = StringBuilder()
        val code = if (line.contains(DATA_LINK, ignoreCase = true)) codeSpans(line).iterator() else emptyList<CodeSpan>().iterator()
        var span: CodeSpan? = null
        var from = 0
        while (read.length <= max && from < line.length) {
            val link = line.indexOf(DATA_LINK, from, ignoreCase = true).takeIf { it >= 0 } ?: line.length
            while ((span == null || span.end <= link) && code.hasNext()) span = code.next()
            val written = span != null && link in span.start until span.end
            // Up to the bracket the address starts at, or all of it when it has no end.
            val end = if (written) -1 else line.indexOf(')', minOf(link + DATA_LINK.length, line.length))
            val upTo = if (end < 0) minOf(link + DATA_LINK.length, line.length) else link + 2
            read.append(line, from, upTo)
            from = if (end < 0) upTo else end
        }
        return read.toString()
    }

    /** What's in backticks from [start] until [end], [ticks] of them on each side. */
    private class CodeSpan(val start: Int, val end: Int, val ticks: Int)

    /**
     * The code spans of a line, in order: from some backticks to the next group of exactly as many. In one pass over the
     * groups, as a pattern tries each start with each end, which takes minutes on a line of thousands of them.
     */
    private fun codeSpans(text: String): List<CodeSpan> {
        val groups = TICKS.findAll(text).map { it.range }.toList()
        // For each group, the next one of the same length.
        val closing = IntArray(groups.size) { -1 }
        val next = mutableMapOf<Int, Int>()
        for (i in groups.indices.reversed()) {
            closing[i] = next.put(groups[i].count(), i) ?: -1
        }
        val spans = mutableListOf<CodeSpan>()
        var i = 0
        while (i < groups.size) {
            val close = closing[i]
            if (close >= 0) spans += CodeSpan(groups[i].first, groups[close].last + 1, groups[i].count())
            i = maxOf(i, close) + 1
        }
        return spans
    }

    /** [text] with each code span as [shown] gives it, from what's between its backticks. */
    private inline fun replaceCode(text: String, shown: (String) -> String): String {
        if ('`' !in text) return text
        val out = StringBuilder()
        var from = 0
        codeSpans(text).forEach { s ->
            out.append(text, from, s.start).append(shown(text.substring(s.start + s.ticks, s.end - s.ticks)))
            from = s.end
        }
        return out.append(text, from, text.length).toString()
    }

    /** One line outside a code block; empty for a rule or a table's rule. */
    private fun plainLine(trimmed: String): String = when {
        RULE.matches(trimmed) || TABLE_RULE.matches(trimmed) -> ""
        trimmed.startsWith("|") -> inline(trimmed).trim('|', ' ').split('|').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" · ")
        else -> {
            val bullet = if (BULLET.containsMatchIn(trimmed)) "• " else ""
            bullet + inline(linePrefix(trimmed))
        }
    }

    /** [text] without its inline marks; what's in backticks stays exactly as written (`__init__.py`, `List<String>`). */
    private fun inline(text: String): String {
        val code = mutableListOf<String>()
        val held = replaceCode(text) { code += it.trim(); "$HOLD${code.lastIndex}$HOLD" }
        return marks(held.replace(AUTOLINK) { m -> m.value.trim('<', '>') }).trim().replace(HELD) { m -> code.getOrElse(m.groupValues[1].toInt()) { "" } }
    }

    /** Drops heading, quote and list markers from the start of a line. */
    fun linePrefix(line: String): String =
        line.replace(HEADING, "").replace(QUOTE, "").replace(TASK, "").replace(BULLET, "").replace(NUMBERED, "$1. ")

    /** [text]'s pictures and links as their text, and no tags, emphasis, backticks or escapes. Addresses stay. */
    fun marks(text: String): String = replaceCode(
        text
            .replace(IMAGE) { m -> m.groupValues[1] }
            .replace(LINK) { m -> m.groupValues[1] }
            .replace(HTML_TAG, ""),
    ) { it }
        .replace(BOLD_STARS) { m -> m.groupValues[1] }
        .replace(BOLD_UNDERSCORES) { m -> m.groupValues[1] }
        .replace(STRIKE) { m -> m.groupValues[1] }
        .replace(ITALIC_STAR) { m -> m.groupValues[1] }
        .replace(ITALIC_UNDERSCORE) { m -> m.groupValues[1] }
        .replace(ESCAPE) { m -> m.groupValues[1] }
        .replace(SPACES, " ")

    /** Cut at [max] characters (or only marked "…" when it's short of them and [more] was left out), at a space when one is near, never through an emoji's two halves. */
    private fun cut(text: String, max: Int, more: Boolean): String {
        // No words at all (a picture alone): nothing to mark.
        if (text.length < max || text.length == max && !more) return if (more && text.isNotEmpty()) "$text…" else text
        val head = text.take(max - 1).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
        val space = head.indexOfLast { it.isWhitespace() }
        return (if (space > max / 2) head.take(space) else head).trimEnd() + "…"
    }

    val THINK = Regex("(?s)<(think|thinking|reasoning)>.*?(</\\1>|$)")

    /** A line that opens a code block: after backticks no more of them, else it's code within the line. */
    val FENCE = Regex("^(`{3,}(?=[^`]*$)|~{3,}).*$")

    // Repeated groups are possessive (`*+`) here: the JVM's own regexes otherwise go one call deeper per repeat and overflow the stack on a long line.
    val TABLE_RULE = Regex("^\\|?\\s*:?-+:?\\s*(?:\\|\\s*:?-+:?\\s*)*+\\|?$")
    val RULE = Regex("^([-*_])(?:\\s*\\1){2,}+$")
    val AUTOLINK = Regex("<(https?://|mailto:)[^>\\s]+>")
    private val HEADING = Regex("^#{1,6}\\s+")
    private val QUOTE = Regex("^(?:>\\s?)++")
    private val TASK = Regex("^[-*+]\\s+\\[[ xX]]\\s+")
    private val BULLET = Regex("^[-*+]\\s+")
    private val NUMBERED = Regex("^(\\d+)[.)]\\s+")
    private val IMAGE = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val LINK = Regex("\\[([^\\]]+)]\\([^)]*\\)")

    /** The names of the tags replies use, but the one-letter ones. */
    private const val TAG_NAMES = "abbr|big|blockquote|br|center|cite|code|dd|del|details|div|dl|dt|em|font|h[1-6]|hr|img|ins|kbd|li|mark|ol|picture|pre|samp|" +
        "small|source|span|strike|strong|sub|summary|sup|table|tbody|td|tfoot|th|thead|tr|tt|ul|var|video"

    /**
     * Those tags with their attributes, in lower or upper case (`<br>`, `<BR>`): `List<Foo>`, `List<Table>`, `Box<A>` and
     * `a <b and c> d` are text.
     */
    private val HTML_TAG = Regex(
        "</?(?:[abipqsu]|$TAG_NAMES|${TAG_NAMES.uppercase()})" +
            "(?:\\s+(?:[a-zA-Z][\\w:-]*\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s\"'>]+)|open|controls))*+\\s*/?>",
    )
    private val TICKS = Regex("`+")
    private val BOLD_STARS = Regex("\\*\\*(.+?)\\*\\*")
    private val BOLD_UNDERSCORES = Regex("(?<![\\w])__(.+?)__(?![\\w])")
    private val STRIKE = Regex("~~(.+?)~~")
    private val ITALIC_STAR = Regex("(?<![\\w*])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![\\w*])")
    private val ITALIC_UNDERSCORE = Regex("(?<![\\w])_(?!\\s)(.+?)(?<!\\s)_(?![\\w])")
    private val ESCAPE = Regex("\\\\([\\\\`*_{}\\[\\]()#+\\-.!|>~])")
    private val SPACES = Regex("[ \\t]+")

    /** Stands in for a code span while the marks around it go: a private-use character no text has. */
    private const val HOLD = '\uE0F1'
    private val HELD = Regex("$HOLD(\\d+)$HOLD")

    /** An image or link that starts and doesn't end. */
    private val HALF_LINK = Regex("!?\\[([^\\[\\]]*)(?:](?:\\([^)]*)?)?$")

    /** Where a link's text ends and an address that is the file itself starts. */
    private const val DATA_LINK = "](data:"

    /** A line is read up to this many times the length asked for: long enough for a few addresses. */
    private const val READ_FACTOR = 16

    /** And never further than this: enough for the longest notice, and a line of nothing but marks stays quick. */
    private const val LINE_CHARS = 4_000
}
