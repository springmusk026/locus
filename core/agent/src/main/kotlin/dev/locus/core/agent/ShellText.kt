package dev.locus.core.agent

/** A here-document [ShellLexer] has seen the start of: `<<EOF`, `<<'EOF'` ([quoted]), `<<-EOF` ([tabs]). */
internal class HereDoc(val delimiter: String, val quoted: Boolean, val tabs: Boolean)

/** The parts of a shell line [ShellLexer] reads as text rather than commands: arithmetic and here-document bodies. */
internal object ShellText {
    /** `$(` that isn't arithmetic (`$((`), or a backtick: the shell runs what's inside. */
    private val SUBSTITUTION = Regex("\\$\\((?!\\()|`")

    /** What plain arithmetic holds: names, numbers, `$x`, operators, brackets. No quotes, braces or substitutions. */
    private val ARITHMETIC = Regex("[\\w\\s+\\-*/%<>=!&|^~?:,.()\\[\\]$#]*")

    /**
     * The index after the `$((…))` that starts at [from] in [text], or -1 when it isn't plain arithmetic:
     * unclosed, not closed by `))` (bash then reads `$((cmd) )` as a command substitution), or holding
     * anything but arithmetic, such as a substitution.
     */
    /** A substitution starts at [at]: a backtick, or `$(` (arithmetic, `$((`, is checked first). */
    private fun substitutionAt(text: String, at: Int) = text[at] == '`' || text.startsWith("$(", at)

    /**
     * Outside quotes, what starts at [at] runs something Locus can't read: a substitution, `<(…)` or `>(…)`, or
     * `f()`, a function whose body runs whenever its name is called.
     */
    fun runsAt(text: String, at: Int): Boolean =
        substitutionAt(text, at) || text.startsWith("<(", at) || text.startsWith(">(", at) || text.startsWith("()", at)

    /**
     * Reads the double-quoted part that opens at [open] into [out]: inside, a backslash escapes only `$`,
     * `` ` ``, `"`, `\` and a newline, and arithmetic is kept as written. The index after the closing quote,
     * or a negative number when it isn't closed or holds a substitution, which the shell runs even there.
     */
    fun doubleQuoted(text: String, open: Int, out: StringBuilder): Int {
        var j = open + 1
        var end = UNCLOSED
        while (end == UNCLOSED && j < text.length) {
            val c = text[j]
            j = when {
                c == '"' -> (j + 1).also { end = it }
                text.startsWith("$((", j) -> copyArithmetic(text, j, out)
                substitutionAt(text, j) -> RUNS
                escape(text, j, out) -> j + 2
                else -> (j + 1).also { out.append(c) }
            }
            if (j < 0) end = RUNS
        }
        return end
    }

    /** Copies the arithmetic at [at] into [out]; the index after it, or -1 when it isn't plain arithmetic. */
    private fun copyArithmetic(text: String, at: Int, out: StringBuilder): Int =
        arithmeticEnd(text, at).also { if (it >= 0) out.append(text, at, it) }

    /** A backslash escape inside double quotes at [at]: appends what it escapes (nothing for a newline) to [out]. */
    private fun escape(text: String, at: Int, out: StringBuilder): Boolean {
        val next = text.getOrNull(at + 1)
        val escapes = text[at] == '\\' && next != null && next in ESCAPED
        if (escapes && next != '\n') out.append(next)
        return escapes
    }

    private const val UNCLOSED = -1
    private const val RUNS = -2
    private const val ESCAPED = "$`\"\\\n"

    fun arithmeticEnd(text: String, from: Int): Int {
        var level = 0
        var j = from + 1
        var end = -1
        while (end < 0 && j < text.length) {
            when (text[j]) {
                '(' -> level++
                ')' -> if (--level == 0) end = j + 1
            }
            j++
        }
        val inner = if (end > 0) text.substring(from + 3, end - 2) else ""
        val plain = end > 0 && text[end - 2] == ')' && "$(" !in inner && ARITHMETIC.matches(inner)
        return if (plain) end else -1
    }

    /**
     * Where the body of [doc] that starts at [from] in [text] ends (after its delimiter line, or the end of
     * the text), and whether the shell runs anything in it: with an unquoted delimiter it expands a
     * substitution (`$(…)`, backticks, `$((cmd) )`) in the body. The body itself is data for the command.
     */
    fun hereDoc(text: String, from: Int, doc: HereDoc): Pair<Int, Boolean> {
        var i = from
        var bodyEnd = -1
        while (bodyEnd < 0 && i < text.length) {
            val newline = text.indexOf('\n', i).let { if (it < 0) text.length else it }
            val line = text.substring(i, newline).removeSuffix("\r").let { if (doc.tabs) it.trimStart('\t') else it }
            if (line == doc.delimiter) bodyEnd = i
            i = (newline + 1).coerceAtMost(text.length)
        }
        val body = text.substring(from, if (bodyEnd < 0) text.length else bodyEnd)
        return i to (!doc.quoted && expands(body))
    }

    private fun expands(body: String): Boolean =
        SUBSTITUTION.containsMatchIn(body) || Regex("\\$\\(\\(").findAll(body).any { arithmeticEnd(body, it.range.first) < 0 }
}
