package dev.locus.core.agent

/** One simple command of a shell line: its words, quotes removed, and the targets of its redirections. */
internal class SimpleCommand(val words: List<String>, val redirects: List<String>)

/**
 * Splits a `/bin/sh -c` line into simple commands the way the shell would before expanding anything,
 * for [NetworkCommand]. Quotes group and are removed, a backslash escapes the next character, `;`, `&`,
 * `|`, newlines and parentheses end a command (so `&&`, `||` and subshells split too), a `#` at the start
 * of a word starts a comment, and a redirection's target (`> /dev/tcp/h/80`, `2>&1`) is kept apart from the
 * words. Arithmetic (`$((i + 1))`) is part of a word. A here-document's body (`cat > app.py <<'EOF'` … `EOF`)
 * is the command's input, not commands, so it is skipped ([ShellText.hereDoc]); a shell or interpreter that
 * reads it as its program is caught by the rule for programs read from input.
 *
 * [commands] is null when the line can't be read without running part of it: an unclosed quote, a
 * command substitution (`$(…)`, backticks, also inside double quotes or in a here-document whose delimiter
 * isn't quoted), a process substitution (`<(…)`) or a function definition (`f() { … }`).
 */
internal class ShellLexer(private val text: String) {
    private var i = 0
    private val commands = mutableListOf<SimpleCommand>()
    private var words = mutableListOf<String>()
    private var redirects = mutableListOf<String>()
    private val word = StringBuilder()
    private var inWord = false
    private var redirectNext = false
    private var quoted = false

    /** After `<<` or `<<-`: the next word is a here-document's delimiter; true when `<<-` strips leading tabs. */
    private var hereTabs: Boolean? = null
    private val hereDocs = mutableListOf<HereDoc>()

    fun commands(): List<SimpleCommand>? {
        while (i < text.length) {
            if (!step()) return null
        }
        endCommand()
        return commands
    }

    /** Reads what starts at [i]; false when the line can't be read. */
    private fun step(): Boolean {
        val c = text[i]
        val next = text.getOrNull(i + 1)
        return when {
            c == '$' && text.startsWith("$((", i) -> arithmetic()
            ShellText.runsAt(text, i) -> false
            c == '\\' -> escape(next)
            c == '\'' -> single()
            c == '"' -> double()
            c == '<' || c == '>' -> redirect()
            else -> plain(c)
        }
    }

    /** A separator, whitespace, a comment, or a character of the current word. */
    private fun plain(c: Char): Boolean {
        var ok = true
        when {
            c in SEPARATORS -> {
                endCommand()
                i++
                if (c == '\n') ok = bodies()
            }
            c.isWhitespace() -> { endWord(); i++ }
            c == '#' && !inWord -> while (i < text.length && text[i] != '\n') i++
            else -> { word.append(c); inWord = true; i++ }
        }
        return ok
    }

    /** At the start of a line: skips the bodies of the here-documents started on the line before. */
    private fun bodies(): Boolean {
        var ok = true
        hereDocs.forEach { doc ->
            val (end, runs) = ShellText.hereDoc(text, i, doc)
            i = end
            if (runs) ok = false
        }
        hereDocs.clear()
        return ok
    }

    /** `$((…))` is part of the word; anything but plain arithmetic can't be read ([ShellText.arithmeticEnd]). */
    private fun arithmetic(): Boolean {
        val end = ShellText.arithmeticEnd(text, i)
        if (end >= 0) {
            word.append(text, i, end)
            inWord = true
            i = end
        }
        return end >= 0
    }

    /** `\x` is `x`; a backslash before a newline joins the lines. */
    private fun escape(next: Char?): Boolean {
        if (next != '\n') {
            word.append(next ?: '\\')
            inWord = true
            quoted = true
        }
        i += 2
        return true
    }

    private fun single(): Boolean {
        val close = text.indexOf('\'', i + 1)
        if (close < 0) return false
        word.append(text, i + 1, close)
        inWord = true
        quoted = true
        i = close + 1
        return true
    }

    /** A double-quoted part ([ShellText.doubleQuoted]); false when it's unclosed or holds a substitution. */
    private fun double(): Boolean {
        val end = ShellText.doubleQuoted(text, i, word)
        if (end >= 0) {
            inWord = true
            quoted = true
            i = end
        }
        return end >= 0
    }

    /**
     * `>`, `>>`, `<`, `<>`, `>&`, `>|`, `<<<`: a file-descriptor number written just before belongs to it.
     * `<<` and `<<-` start a here-document whose delimiter is the next word.
     */
    private fun redirect(): Boolean {
        if (inWord && word.all(Char::isDigit)) {
            word.clear()
            inWord = false
        } else {
            endWord()
        }
        if (text.startsWith("<<", i) && !text.startsWith("<<<", i)) {
            i += 2
            hereTabs = text.getOrNull(i) == '-'
            if (hereTabs == true) i++
        } else {
            while (i < text.length && text[i] in "<>&|-") i++
            redirectNext = true
        }
        return true
    }

    private fun endWord() {
        if (!inWord) return
        val tabs = hereTabs
        when {
            tabs != null -> hereDocs += HereDoc(word.toString(), quoted, tabs)
            redirectNext -> redirects += word.toString()
            else -> words += word.toString()
        }
        hereTabs = null
        redirectNext = false
        quoted = false
        word.clear()
        inWord = false
    }

    private fun endCommand() {
        endWord()
        redirectNext = false
        hereTabs = null
        if (words.isNotEmpty() || redirects.isNotEmpty()) commands += SimpleCommand(words, redirects)
        words = mutableListOf()
        redirects = mutableListOf()
    }

    private companion object {
        const val SEPARATORS = ";&|\n\r()"
    }
}
