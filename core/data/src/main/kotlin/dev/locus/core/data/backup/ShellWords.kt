package dev.locus.core.data.backup

/** How a word was quoted, so a word that changes is written back the same way. */
internal enum class Quoting { NONE, SINGLE, DOUBLE }

/**
 * One piece of a shell command line, with its place in the line ([start] until [end]), so a line whose words don't
 * change comes back byte for byte.
 */
internal class ShellWord(
    val start: Int,
    val end: Int,
    /** What the program gets: quotes taken off and backslashes applied; `$NAME`, `${…}`, `$(…)` and backticks as written. */
    val value: String,
    /** The first quotes in the word, for writing a changed word back. */
    val quoting: Quoting,
    val kind: Kind = Kind.WORD,
    /**
     * Where a quote, `${`, `$(` or backtick that never closes opens, in the line, or -1. The word runs to the end of the
     * line; [readable] is its value before that point.
     */
    val brokenAt: Int = -1,
    val readable: String = value,
) {
    enum class Kind { WORD, OPERATOR, COMMENT }

    val broken: Boolean get() = brokenAt >= 0
}

/**
 * Splits a command line into [ShellWord]s the way `/bin/sh` reads it: blanks between words, single and double quotes
 * (backslashes inside double quotes), `$'…'`, backslashes outside quotes, quotes in the middle of a word
 * (`--token="Bearer x"`), `${…}`, `$(…)` and backticks kept whole, operators (`;`, `&&`, `|`, `>`, `(`) as their own
 * pieces and a `#` that starts a word as a comment to the end of the line. Nothing is expanded. One pass, plus one
 * scan of each `$(…)` for its end: linear in the line.
 */
internal class ShellWords private constructor(private val line: String) {
    private var i = 0
    private var quoting = Quoting.NONE
    private val value = StringBuilder()

    private fun all(): List<ShellWord> = buildList {
        while (true) {
            while (i < line.length && line[i] in BLANKS) i++
            if (i >= line.length) break
            add(next())
        }
    }

    private fun next(): ShellWord {
        val start = i
        return when (line[i]) {
            '#' -> {
                val end = line.indexOfAny(charArrayOf('\n', '\r'), start).let { if (it < 0) line.length else it }
                ShellWord(start, end, line.substring(start + 1, end), Quoting.NONE, ShellWord.Kind.COMMENT).also { i = end }
            }
            in OPERATORS -> {
                while (i < line.length && line[i] in OPERATORS) i++
                ShellWord(start, i, line.substring(start, i), Quoting.NONE, ShellWord.Kind.OPERATOR)
            }
            else -> word(start)
        }
    }

    private fun word(start: Int): ShellWord {
        value.setLength(0)
        quoting = Quoting.NONE
        while (i < line.length && line[i] !in BLANKS && line[i] !in OPERATORS) {
            val at = i
            val readable = value.toString()
            if (!part()) {
                i = line.length
                return ShellWord(start, i, value.toString(), quoting, brokenAt = at, readable = readable)
            }
        }
        return ShellWord(start, i, value.toString(), quoting)
    }

    /** Reads one part of a word into [value]; false when it opens something that never closes. */
    private fun part(): Boolean = when (line[i]) {
        '\'' -> single()
        '"' -> double()
        '\\' -> {
            if (i + 1 < line.length) value.append(line[i + 1]) else value.append('\\')
            i = minOf(i + 2, line.length)
            true
        }
        '$' -> dollar()
        '`' -> raw(closing(line, i + 1, '`'))
        else -> {
            value.append(line[i++])
            true
        }
    }

    private fun single(): Boolean {
        val close = line.indexOf('\'', i + 1)
        if (close < 0) return false
        if (quoting == Quoting.NONE) quoting = Quoting.SINGLE
        value.append(line, i + 1, close)
        i = close + 1
        return true
    }

    private fun double(): Boolean {
        val out = StringBuilder()
        val close = doubleEnd(i + 1, out)
        if (close < 0) return false
        if (quoting == Quoting.NONE) quoting = Quoting.DOUBLE
        value.append(out)
        i = close + 1
        return true
    }

    /** Reads double-quoted text from [from] into [out]; the closing quote's place, or -1 if something never closes. */
    private fun doubleEnd(from: Int, out: StringBuilder): Int {
        var j = from
        while (j < line.length && line[j] != '"') {
            when {
                line[j] == '\\' && j + 1 < line.length -> {
                    if (line[j + 1] !in DOUBLE_ESCAPES) out.append('\\')
                    out.append(line[j + 1])
                    j += 2
                }
                line.startsWith("$(", j) || line[j] == '`' -> {
                    val end = if (line[j] == '`') closing(line, j + 1, '`') else substitutionEnd(line, j + 2)
                    if (end < 0) return -1
                    out.append(line, j, end)
                    j = end
                }
                else -> out.append(line[j++])
            }
        }
        return if (j < line.length) j else -1
    }

    /** `$'…'`, `${…}`, `$(…)` or a plain `$`. */
    private fun dollar(): Boolean = when {
        line.startsWith("$'", i) -> ansi()
        line.startsWith("\${", i) -> raw(line.indexOf('}', i + 2).let { if (it < 0) -1 else it + 1 })
        line.startsWith("$(", i) -> raw(substitutionEnd(line, i + 2))
        else -> {
            value.append(line[i++])
            true
        }
    }

    /** `$'…'`: like single quotes, where `\'` and `\\` stand for themselves. */
    private fun ansi(): Boolean {
        var j = i + 2
        val out = StringBuilder()
        while (j < line.length && line[j] != '\'') {
            if (line[j] == '\\' && j + 1 < line.length) {
                if (line[j + 1] == '\'' || line[j + 1] == '\\') out.append(line[j + 1]) else out.append(line, j, j + 2)
                j += 2
            } else {
                out.append(line[j++])
            }
        }
        if (j >= line.length) return false
        if (quoting == Quoting.NONE) quoting = Quoting.SINGLE
        value.append(out)
        i = j + 1
        return true
    }

    /** The text from [i] to [end] (exclusive) as written; false when [end] is -1 (it never closes). */
    private fun raw(end: Int): Boolean {
        if (end < 0) return false
        value.append(line, i, end)
        i = end
        return true
    }

    companion object {
        private const val BLANKS = " \t"
        private const val OPERATORS = ";&|<>()\n\r"
        private const val DOUBLE_ESCAPES = "\"\\\$`"
        private const val UNSAFE_BARE = " \t\n\r'\"\\;&|<>()`"

        fun split(line: String): List<ShellWord> = ShellWords(line).all()

        /**
         * Just past the `)` that closes a `$(` whose inside starts at [from] in [text], or -1. Quotes and backslashes
         * inside are read past, and nested parentheses counted.
         */
        fun substitutionEnd(text: String, from: Int): Int {
            var depth = 1
            var j = from
            var end = -1
            while (j < text.length && end < 0) {
                when (text[j]) {
                    '\\' -> j++
                    '\'' -> j = text.indexOf('\'', j + 1).let { if (it < 0) text.length else it }
                    '"' -> j = closingDouble(text, j + 1).let { if (it < 0) text.length else it }
                    '(' -> depth++
                    ')' -> if (--depth == 0) end = j + 1
                }
                j++
            }
            return end
        }

        /** Just past the [quote] that closes one opened before [from] in [text], skipping backslashed ones; -1 if none. */
        fun closing(text: String, from: Int, quote: Char): Int {
            var j = from
            while (j < text.length && text[j] != quote) j += if (text[j] == '\\') 2 else 1
            return if (j < text.length) j + 1 else -1
        }

        private fun closingDouble(text: String, from: Int): Int {
            var j = from
            while (j < text.length && text[j] != '"') j += if (text[j] == '\\') 2 else 1
            return if (j < text.length) j else -1
        }

        /** Characters a word can hold with no quotes around it, and mean the same. `$`, `{` and `}` only where expansion is meant. */
        private fun plain(c: Char, expands: Boolean) = c.isLetterOrDigit() || c in "_@%+=:,./-" || (expands && c in "\${}")

        /**
         * [value] written as one shell word: bare when it can be, else in quotes like [like]'s. In double quotes `$` is
         * left as it is (a `$NAME` kept from the original still expands); in single quotes nothing expands.
         */
        fun quote(value: String, like: Quoting): String {
            val expands = like != Quoting.SINGLE
            // A word written bare stays bare while it holds nothing that ends or splits a word (`?` and `*` included).
            val bare = if (like == Quoting.NONE) value.none { it in UNSAFE_BARE } && !value.startsWith("#") else value.all { plain(it, expands) }
            if (value.isNotEmpty() && bare) return value
            val double = like == Quoting.DOUBLE || (like == Quoting.NONE && '$' in value)
            return if (double) {
                "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("`", "\\`") + "\""
            } else {
                "'" + value.replace("'", "'\\''") + "'"
            }
        }
    }
}
