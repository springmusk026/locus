package dev.locus.core.agent

/**
 * A here-document [ShellLexer] has seen the start of: `<<EOF`, `<<'EOF'` ([quoted]), `<<-EOF` ([tabs]), for
 * the simple command at [command] in the lexer's list.
 */
internal class HereDoc(val delimiter: String, val quoted: Boolean, val tabs: Boolean, val command: Int)

/**
 * A here-document's body as [ShellText.hereDoc] read it: where it ends, whether the shell runs a substitution
 * in it ([runs]), and its text when that is exactly what the command reads ([program]): null when the
 * shell expands something in it (an unquoted delimiter with `$`, a backtick or a backslash in the body).
 */
internal class HereBody(val end: Int, val runs: Boolean, val program: String?)

/** The parts of a shell line [ShellLexer] reads as text rather than commands: arithmetic, quotes and here-document bodies. */
internal object ShellText {
    /**
     * What [ShellLexer] puts in a word for a command or process substitution (`$(…)`, backticks, `<(…)`),
     * whose command it reads on its own: what it prints isn't known, so a program word holding it can't be
     * read (it has a `$`), and [NetworkCommand] reads the words around it only where they're plain data.
     */
    const val MARK = "\$\u0000"

    /** [MARK] for an unquoted substitution, whose output the shell splits into words (any of them an option). */
    const val SPLIT_MARK = "$MARK\u0003"

    /**
     * What [ShellLexer] puts before a `$` the shell expands (`$x`, `${x}`, `$1`, `$'…'`, `$"…"`, outside single
     * quotes): the word's text there isn't what runs, so a subcommand, inline code or a sourced path holding it
     * can't be read. `$` in single quotes stays as it is (`awk '{print $1}'`).
     */
    const val VAR = '\u0002'

    /** [word] without [VAR] marks: its text as written. */
    fun plain(word: String): String = if (VAR in word) word.replace(VAR.toString(), "") else word

    /** Whether the `$` at [at] starts an expansion: a name, a digit, `{`, a special parameter, or (outside double quotes) `'` or `"`. */
    fun expansionAt(text: String, at: Int, inDouble: Boolean): Boolean {
        val next = text.getOrNull(at + 1) ?: return false
        return next.isLetterOrDigit() || next == '_' || next == '{' || next in "@*#?!-$" || !inDouble && (next == '\'' || next == '"')
    }


    /** `$(` that isn't arithmetic (`$((`), or a backtick: the shell runs what's inside. */
    private val SUBSTITUTION = Regex("\\$\\((?!\\()|`")

    /** What plain arithmetic holds: names, numbers, `$x`, operators, brackets. No quotes, braces or substitutions. */
    val ARITHMETIC = Regex("[\\w\\s+\\-*/%<>=!&|^~?:,.()\\[\\]$#]*")

    /** A substitution starts at [at]: a backtick, or `$(` (arithmetic, `$((`, is checked first). */
    fun substitutionAt(text: String, at: Int) = text[at] == '`' || text.startsWith("$(", at)

    /**
     * Reads the double-quoted part that opens at [open] into [out]: inside, a backslash escapes only `$`,
     * `` ` ``, `"`, `\` and a newline, and arithmetic is kept as written. A substitution is handed to
     * [substitution], which reads it and returns the index after it (negative when it can't). The index
     * after the closing quote, or a negative number when it isn't closed or a substitution can't be read.
     */
    fun doubleQuoted(text: String, open: Int, out: StringBuilder, substitution: (Int) -> Int): Int {
        var j = open + 1
        var end = UNCLOSED
        while (end == UNCLOSED && j < text.length) {
            val c = text[j]
            j = when {
                c == '"' -> (j + 1).also { end = it }
                text.startsWith("$((", j) -> copyArithmetic(text, j, out)
                substitutionAt(text, j) -> substitution(j)
                c == '$' && expansionAt(text, j, inDouble = true) -> (j + 1).also { out.append(VAR).append('$') }
                escape(text, j, out) -> j + 2
                else -> (j + 1).also { out.append(c) }
            }
            if (j < 0) end = RUNS
        }
        return end
    }

    /**
     * The backquoted substitution that opens at [open]: the command inside, with the backslashes the shell
     * removes there removed (before `` ` ``, `$` and `\`), and the index after the closing backtick. Null
     * when it isn't closed.
     */
    fun backquoted(text: String, open: Int): Pair<String, Int>? {
        val inner = StringBuilder()
        var j = open + 1
        while (j < text.length && text[j] != '`') {
            val next = text.getOrNull(j + 1)
            if (text[j] == '\\' && next != null && next in "`$\\") {
                inner.append(next)
                j += 2
            } else {
                inner.append(text[j])
                j++
            }
        }
        return if (j < text.length) inner.toString() to j + 1 else null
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

    /**
     * The index after the `$((…))` that starts at [from] in [text], or -1 when it isn't plain arithmetic:
     * unclosed, not closed by `))` (bash then reads `$((cmd) )` as a command substitution), or holding
     * anything but arithmetic, such as a substitution.
     */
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
     * The body of [doc] that starts at [from] in [text] ([HereBody]): where it ends (after its delimiter
     * line, or the end of the text), and whether the shell runs anything in it: with an unquoted delimiter
     * it expands a substitution (`$(…)`, backticks, `$((cmd) )`) in the body. For most commands the body is
     * data; a shell or interpreter reads it as its program.
     */
    fun hereDoc(text: String, from: Int, doc: HereDoc): HereBody {
        var i = from
        var bodyEnd = -1
        while (bodyEnd < 0 && i < text.length) {
            val newline = text.indexOf('\n', i).let { if (it < 0) text.length else it }
            val line = text.substring(i, newline).removeSuffix("\r").let { if (doc.tabs) it.trimStart('\t') else it }
            if (line == doc.delimiter) bodyEnd = i
            i = (newline + 1).coerceAtMost(text.length)
        }
        val body = text.substring(from, if (bodyEnd < 0) text.length else bodyEnd)
        val plain = doc.quoted || body.none { it == '$' || it == '`' || it == '\\' }
        return HereBody(i, !doc.quoted && expands(body), body.takeIf { plain })
    }

    private fun expands(body: String): Boolean =
        SUBSTITUTION.containsMatchIn(body) || Regex("\\$\\(\\(").findAll(body).any { arithmeticEnd(body, it.range.first) < 0 }
}
