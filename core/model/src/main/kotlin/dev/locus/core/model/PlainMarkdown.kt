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
            val whole = lines.next().replace(DATA_ADDRESS, "()")
            val line = head(whole, minOf(max * READ_FACTOR, LINE_CHARS))
            more = more || line.length < whole.length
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

    /** The start of a very long [line], never through a link: one cut in its address is its text, as half of one would show its marks. */
    private fun head(line: String, max: Int): String =
        if (line.length <= max) line else line.take(max).replace(HALF_LINK) { m -> if (']' in m.value) m.groupValues[1] else "" }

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
        val held = text.replace(INLINE_CODE) { m -> code += m.groupValues[2].trim(); "$HOLD${code.lastIndex}$HOLD" }
        return marks(held.replace(AUTOLINK) { m -> m.value.trim('<', '>') }).trim().replace(HELD) { m -> code.getOrElse(m.groupValues[1].toInt()) { "" } }
    }

    /** Drops heading, quote and list markers from the start of a line. */
    fun linePrefix(line: String): String =
        line.replace(HEADING, "").replace(QUOTE, "").replace(TASK, "").replace(BULLET, "").replace(NUMBERED, "$1. ")

    /** [text]'s pictures and links as their text, and no tags, emphasis, backticks or escapes. Addresses stay. */
    fun marks(text: String): String = text
        .replace(IMAGE) { m -> m.groupValues[1] }
        .replace(LINK) { m -> m.groupValues[1] }
        .replace(HTML_TAG, "")
        .replace(INLINE_CODE) { m -> m.groupValues[2] }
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
    private val INLINE_CODE = Regex("(`+)(.+?)\\1")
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

    /** A picture or file inside its link (`data:`), often longer than the whole reply: only the link's text says anything. */
    private val DATA_ADDRESS = Regex("\\(data:[^)\\s]*\\)", RegexOption.IGNORE_CASE)

    /** A line is read up to this many times the length asked for: long enough for a few addresses. */
    private const val READ_FACTOR = 16

    /** And never further than this: enough for the longest notice, and a line of nothing but marks stays quick. */
    private const val LINE_CHARS = 4_000
}
