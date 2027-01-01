package dev.locus.core.agent

/**
 * Splits a `/bin/sh -c` line into simple commands the way the shell would before expanding anything,
 * for [NetworkCommand]. Quotes group and are removed, a backslash escapes the next character, `;`, `&`,
 * `|`, newlines and parentheses end a command (so `&&`, `||` and subshells split too), a `#` at the start
 * of a word starts a comment, and a redirection's target (`> /dev/tcp/h/80`, `2>&1`) is kept apart from the
 * words. Arithmetic (`$((i + 1))`) is part of a word, and a `case` pattern (`*)`) isn't a command.
 *
 * A command or process substitution (`$(…)`, backticks, `<(…)`, `>(…)`, also inside double quotes) is read
 * the same way, nested: its simple commands come after the line's own, and the word it is in gets
 * [ShellText.MARK] where its output goes. A here-document's body (`cat > app.py <<'EOF'` … `EOF`) is the
 * command's input, not commands: it is kept with its command ([SimpleCommand.program]) for a shell or
 * interpreter that reads it as its program.
 *
 * [commands] is null when the line can't be read without running part of it: an unclosed quote,
 * substitution or `case` pattern, a here-document whose delimiter isn't quoted and whose body holds a substitution, a
 * substitution nested deeper than [MAX_DEPTH], or a function definition (`f() { … }`).
 */
internal class ShellLexer(
    private val text: String,
    private val depth: Int = 0,
    start: Int = 0,
    /** Read as `$(…)` from [start]: an unmatched `)` ends it. */
    private val nested: Boolean = false,
    /** False inside `((…))`, where bash reads `<<` as a shift: no here-documents start. */
    private val hereDocs: Boolean = true,
) {
    private var i = start
    private val own = if (depth > 0) ShellGroup(null, apart = true) else null
    private val out = CommandBuilder(own)
    private val inner = mutableListOf<SimpleCommand>()

    /** Notes a lexer that reads a substitution of the current command. */
    private val held: (ShellLexer) -> Unit = { out.substitutions += listOfNotNull(it.own) }
    private var parens = 0

    /** For a nested lexer: the index after its closing `)`, or -1 while it's open. */
    var end = -1
        private set

    fun commands(): List<SimpleCommand>? {
        var ok = depth <= MAX_DEPTH
        while (ok && end < 0 && i < text.length) ok = step()
        out.endCommand()
        // A `case` pattern still open at the end: bash would fail, but what runs isn't clear.
        val closed = !out.pattern && (!nested || end >= 0)
        return if (ok && closed) out.commands + inner else null
    }

    /** Reads what starts at [i]; false when the line can't be read. */
    private fun step(): Boolean {
        val c = text[i]
        val next = text.getOrNull(i + 1)
        return when {
            out.expectsDelimiter(c) -> moved(ShellWords.delimiter(text, i, out))
            c == '$' -> dollar(next)
            c in "`<>" && (c == '`' || next == '(') -> substitute(i, split = c == '`').also { i = it } >= 0
            text.startsWith("((", i) && !out.inWord -> arithmeticCommand()
            text.startsWith("()", i) -> false
            c in "\\'" -> moved(ShellWords.literal(text, i, out))
            c == '"' -> double()
            c in "<>" -> redirect()
            else -> plain(c)
        }
    }

    /** Moves to [end], what a [ShellWords] reader returned; false when it couldn't read (-1). */
    private fun moved(end: Int): Boolean {
        if (end >= 0) i = end
        return end >= 0
    }

    /**
     * What a `$` starts: `$((…))` and `$[…]` arithmetic are part of the word; `$(…)` is a substitution; an
     * expansion (`$x`, `${x}`, `$'…'`) gets [ShellText.VAR] before it; anything else is a plain `$`.
     */
    private fun dollar(next: Char?): Boolean = when {
        text.startsWith("$((", i) -> moved(ShellWords.copy(text, i, ShellText.arithmeticEnd(text, i), out))
        next == '(' -> substitute(i, split = true).also { i = it } >= 0
        next == '[' -> moved(ShellWords.copy(text, i, ShellWords.bracketArithmeticEnd(text, i), out))
        ShellText.expansionAt(text, i, inDouble = false) -> true.also { out.append("${ShellText.VAR}$"); i++ }
        else -> plain('$')
    }

    /** A separator, whitespace, a comment, or a character of the current word. */
    private fun plain(c: Char): Boolean {
        var ok = true
        when {
            c in SEPARATORS -> ok = separator(c)
            // Only these two, as in a shell: a no-break space, say, is part of a word, so `a\u00A0#` starts no comment.
            c == ' ' || c == '\t' -> { out.endWord(); i++ }
            c == '#' && !out.inWord -> while (i < text.length && text[i] != '\n') i++
            // The `{` of `${x}` belongs to the variable.
            else -> { out.bare(c, expansion = c == '{' && i > 0 && text[i - 1] == '$' && out.word.endsWith("${ShellText.VAR}$")); i++ }
        }
        return ok
    }

    /**
     * `;`, `&`, `|`, a newline or a parenthesis ends the command, except inside a `case` pattern, where `|`
     * and an opening `(` only separate words and `)` ends the pattern. A nested lexer's unmatched `)` ends it.
     */
    private fun separator(c: Char): Boolean {
        val closes = nested && c == ')' && parens == 0 && !out.pattern
        if (out.pattern && c in "|()") {
            out.patternSeparator(c)
        } else {
            out.endCommand()
            out.group = out.group.after(c)
            parens = (parens + PARENS.getOrDefault(c, 0)).coerceAtLeast(0)
        }
        if (c == ';' && text.getOrNull(i + 1) in CASE_ENDS) out.patternNext()
        i++
        if (closes) end = i
        return c != '\n' || bodies()
    }

    /** At the start of a line: reads the bodies of the here-documents started on the line before. */
    private fun bodies(): Boolean {
        var ok = true
        out.hereDocs.forEach { doc ->
            val body = ShellText.hereDoc(text, i, doc)
            i = body.end
            if (body.runs) ok = false
            out.commands.getOrNull(doc.command)?.hereDoc(body.program)
        }
        out.hereDocs.clear()
        return ok
    }

    /**
     * Reads the substitution at [at] (`$(…)`, `<(…)`, `>(…)` or backquoted) into its own commands, and
     * [ShellText.MARK] into the word ([ShellText.SPLIT_MARK] when it is unquoted, so its output is split into
     * words that may be options); the index after it, or -1 when it can't be read.
     */
    private fun substitute(at: Int, split: Boolean = false): Int {
        val read: Pair<List<SimpleCommand>?, Int> = if (text[at] == '`') {
            ShellText.backquoted(text, at)?.let { (command, after) -> ShellLexer(command, depth + 1).also(held).commands() to after } ?: (null to -1)
        } else {
            ShellLexer(text, depth + 1, at + 2, nested = true).also(held).let { it.commands() to it.end }
        }
        val commands = read.first
        if (commands != null) {
            inner += commands
            out.append(if (split) ShellText.SPLIT_MARK else ShellText.MARK)
        }
        return if (commands == null) -1 else read.second
    }

    /**
     * `((…))` (also a `for ((…))` header): bash reads it as arithmetic, where `<<` is a shift, and busybox's
     * `/bin/sh` as two nested subshells. Both are covered: what's inside is read as commands with no
     * here-documents, and the line goes on after `))`. Anything but plain arithmetic is read as subshells,
     * unless it has a `<<`, which can't be read.
     */
    private fun arithmeticCommand(): Boolean {
        val matched = matchedParens ?: ShellWords.Parens(text).also { matchedParens = it }
        val end = ShellWords.arithmeticCommandEnd(text, i, matched)
        val inside = if (end >= 0) text.substring(i + 2, end - 2) else ""
        val read = if (end >= 0) ShellLexer(inside, depth + 1, hereDocs = false).commands() else null
        return when {
            // A comment to the subshells, which hides the `))` from them, and not to bash.
            COMMENT.containsMatchIn(inside) -> false
            read != null -> true.also { out.endCommand(); inner += read; i = end }
            end >= 0 || shifts.later(i) -> false
            else -> plain(text[i])
        }
    }

    /** Matched once, when the first `((` is read ([ShellWords.Parens]). */
    private var matchedParens: ShellWords.Parens? = null

    private val shifts by lazy { ShellWords.LineShifts(text) }

    /** A double-quoted part ([ShellText.doubleQuoted]); false when it's unclosed or a substitution in it can't be read. */
    private fun double(): Boolean {
        val end = ShellText.doubleQuoted(text, i, out.word) { substitute(it) }
        if (end >= 0) {
            out.inWord = true
            out.quoted = true
            i = end
        }
        return end >= 0
    }

    /**
     * `>`, `>>`, `<`, `<>`, `>&`, `>|`, `<<<`: a file-descriptor number written just before belongs to it.
     * `<<` and `<<-` start a here-document whose delimiter is the next word. Each one that starts with `<`
     * reads into the command.
     */
    private fun redirect(): Boolean {
        if (out.inWord && out.word.all(Char::isDigit)) {
            out.word.clear()
            out.inWord = false
        } else {
            out.endWord()
        }
        if (text[i] == '<') out.inputs++
        if (text[i] == '>' || text.startsWith("<>", i)) out.writes = true
        if (hereDocs && text.startsWith("<<", i) && !text.startsWith("<<<", i)) {
            i += 2
            out.hereTabs = text.getOrNull(i) == '-'
            if (out.hereTabs == true) i++
        } else {
            while (i < text.length && text[i] in "<>&|") i++
            // `>&-` closes and has no target; what follows is the command's next word. Elsewhere a `-` is a file's name.
            val closes = text[i - 1] == '&' && text.getOrNull(i) == '-'
            if (closes) i++
            out.redirectNext = !closes
        }
        return true
    }

    private companion object {
        const val SEPARATORS = ";&|\n()"
        val PARENS = mapOf('(' to 1, ')' to -1)

        /** What follows a `;` that ends a `case` branch (`;;`, `;&`). */
        val CASE_ENDS = setOf(';', '&')

        /** A `#` where a shell would start a comment. */
        val COMMENT = Regex("(?:^|[ \t\n;&|()])#")

        /** How deeply substitutions may nest. */
        const val MAX_DEPTH = 8
    }
}
