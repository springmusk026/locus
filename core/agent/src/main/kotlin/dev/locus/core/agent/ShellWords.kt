package dev.locus.core.agent

/**
 * Parts of a shell line [ShellLexer] copies into the current word ([CommandBuilder]) as they are: quotes,
 * escapes, arithmetic, and a here-document's delimiter. Each returns the index after what it read, or -1
 * when it can't be read.
 */
internal object ShellWords {
    /** A backslash escape or a single-quoted part at [at]. */
    fun literal(text: String, at: Int, out: CommandBuilder): Int = if (text[at] == '\\') escape(text, at, out) else single(text, at, out)

    /** `'…'`: its text as it is. */
    private fun single(text: String, at: Int, out: CommandBuilder): Int {
        val close = text.indexOf('\'', at + 1)
        if (close >= 0) {
            out.append(text.substring(at + 1, close))
            out.quoted = true
        }
        return if (close < 0) -1 else close + 1
    }

    /** `\x` is `x`; a backslash before a newline joins the lines. */
    fun escape(text: String, at: Int, out: CommandBuilder): Int {
        val next = text.getOrNull(at + 1)
        if (next != '\n') {
            out.append((next ?: '\\').toString())
            out.quoted = true
        }
        return at + 2
    }

    /** Copies `text[at, end)` (arithmetic, read by [ShellText.arithmeticEnd] or [bracketArithmeticEnd]) into the word; -1 when [end] is. */
    fun copy(text: String, at: Int, end: Int, out: CommandBuilder): Int {
        if (end >= 0) out.append(text.substring(at, end))
        return end
    }

    /** Whether [c] can be part of a here-document's delimiter word. */
    fun delimiterChar(c: Char): Boolean = !c.isWhitespace() && c !in ";&|\n\r()<>"

    /**
     * A here-document's delimiter, taken as bash takes it: quotes and backslashes removed, nothing expanded
     * (`<<"$(x)"` ends at a line `$(x)`). `$'…'` or `$"…"` there can't be read.
     */
    fun delimiter(text: String, at: Int, out: CommandBuilder): Int {
        var i = at
        while (i >= 0 && i < text.length && delimiterChar(text[i])) {
            val c = text[i]
            i = when {
                c == '$' && text.getOrNull(i + 1).let { it == '\'' || it == '"' } -> -1
                c == '\'' || c == '"' -> quoted(text, i, out)
                c == '\\' -> escape(text, i, out)
                else -> (i + 1).also { out.append(c.toString()) }
            }
        }
        out.endWord()
        return i
    }

    /** A quoted part of a delimiter, taken literally. */
    private fun quoted(text: String, at: Int, out: CommandBuilder): Int {
        val close = text.indexOf(text[at], at + 1)
        if (close >= 0) {
            out.append(text.substring(at + 1, close))
            out.quoted = true
        }
        return if (close < 0) -1 else close + 1
    }

    /**
     * The index after the arithmetic command `((…))` whose first `(` is at [open], or -1 when it isn't one Locus
     * reads as plain arithmetic (a `for ((…; …; …))` header included).
     */
    fun arithmeticCommandEnd(text: String, open: Int, parens: Parens): Int {
        val end = parens.close(open) + 1
        val plain = end > open + 3 && text[end - 2] == ')' && parens.plain(open + 2, end - 2)
        return if (plain) end else -1
    }

    /**
     * The parentheses of one text, matched once (quotes aren't read), and where it holds anything but
     * arithmetic (a character outside it, or `$(`), counted up to each index: so any `((…))` is checked in
     * constant time, and a line of 64 KB of `(` is read in linear time.
     */
    class Parens(text: String) {
        private val closes = IntArray(text.length) { -1 }
        private val bad = IntArray(text.length + 1)

        init {
            val open = ArrayDeque<Int>()
            text.forEachIndexed { j, c ->
                if (c == '(') open.addLast(j) else if (c == ')') open.removeLastOrNull()?.let { closes[it] = j }
                val substitution = c == '$' && text.getOrNull(j + 1) == '('
                bad[j + 1] = bad[j] + if (!arithmetic(c) || substitution) 1 else 0
            }
        }

        /** The index of the `)` that closes the `(` at [open], or -1. */
        fun close(open: Int): Int = closes[open]

        /** Whether `text[from, to)` is plain arithmetic. */
        fun plain(from: Int, to: Int): Boolean = from <= to && bad[to] == bad[from]

        private fun arithmetic(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c in " \t\n\u000B\u000C\r" || c in ARITHMETIC_CHARS
    }

    /** Where `<<` comes last on each line of [text], found once per line, so asking at each `((` of a long line stays linear. */
    class LineShifts(private val text: String) {
        private var lineEnd = -1
        private var lastShift = -1

        /** Whether a `<<` comes at or after [at] on its line. */
        fun later(at: Int): Boolean {
            if (at >= lineEnd) {
                lineEnd = text.indexOf('\n', at).let { if (it < 0) text.length else it }
                lastShift = -1
                var j = lineEnd - 2
                while (lastShift < 0 && j >= at) {
                    if (text[j] == '<' && text[j + 1] == '<') lastShift = j
                    j--
                }
            }
            return lastShift >= at
        }
    }

    private const val ARITHMETIC_CHARS = "+-*/%<>=!&|^~?:,.()[]$#;"

    /** `$[…]`, bash's old arithmetic, from the `$` at [at]: the index after its `]`, or -1 when it isn't plain arithmetic. */
    fun bracketArithmeticEnd(text: String, at: Int): Int {
        val close = text.indexOf(']', at + 2)
        val inner = if (close > 0) text.substring(at + 2, close) else ""
        return if (close > 0 && "$(" !in inner && ShellText.ARITHMETIC.matches(inner)) close + 1 else -1
    }

}
