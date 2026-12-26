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
        // Marks take room too, so more than [max] is read; a report of hundreds of kilobytes isn't.
        val lines = markdown.take(max * READ_FACTOR).replace(THINK, " ").lines()
        val out = mutableListOf<String>()
        var fence: String? = null
        lines.forEach { line ->
            val trimmed = line.trim()
            val open = fence
            when {
                open != null -> if (trimmed.startsWith(open)) fence = null else out += line.trimEnd()
                else -> {
                    fence = FENCE.matchEntire(trimmed)?.groupValues?.get(1)
                    if (fence == null) out += plainLine(trimmed)
                }
            }
        }
        return cut(out.filter { it.isNotBlank() }.joinToString("\n").trim(), max)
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

    /** Cut at [max] characters, at a space when one is near, never through an emoji's two halves. */
    private fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        val head = text.take(max - 1).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
        val space = head.indexOfLast { it.isWhitespace() }
        return (if (space > max / 2) head.take(space) else head).trimEnd() + "…"
    }

    val THINK = Regex("(?s)<(think|thinking|reasoning)>.*?(</\\1>|$)")
    val FENCE = Regex("^(`{3,}|~{3,}).*$")
    val TABLE_RULE = Regex("^\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?$")
    val RULE = Regex("^([-*_])(\\s*\\1){2,}$")
    val AUTOLINK = Regex("<(https?://|mailto:)[^>\\s]+>")
    private val HEADING = Regex("^#{1,6}\\s+")
    private val QUOTE = Regex("^(>\\s?)+")
    private val TASK = Regex("^[-*+]\\s+\\[[ xX]]\\s+")
    private val BULLET = Regex("^[-*+]\\s+")
    private val NUMBERED = Regex("^(\\d+)[.)]\\s+")
    private val IMAGE = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val LINK = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    private val HTML_TAG = Regex("</?[a-zA-Z][^>]*>")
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
    private const val READ_FACTOR = 4
}
