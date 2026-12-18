package dev.locus.core.agent

/** One simple command of a shell line: its words, quotes removed, and the targets of its redirections. */
internal class SimpleCommand(val words: List<String>, val redirects: List<String>)

/**
 * Splits a `/bin/sh -c` line into simple commands the way the shell would before expanding anything,
 * for [NetworkCommand]. Quotes group and are removed, a backslash escapes the next character, `;`, `&`,
 * `|`, newlines and parentheses end a command (so `&&`, `||` and subshells split too), a `#` at the start
 * of a word starts a comment, and a redirection's target (`> /dev/tcp/h/80`, `2>&1`, `<<EOF`) is kept apart
 * from the words. A here-document's lines are read as commands of their own, which errs towards finding more.
 *
 * [commands] is null when the line can't be read without running part of it: an unclosed quote, a
 * command substitution (`$(…)`, backticks, also inside double quotes), a process substitution (`<(…)`) or a
 * function definition (`f() { … }`).
 */
internal class ShellLexer(private val text: String) {
    private var i = 0
    private val commands = mutableListOf<SimpleCommand>()
    private var words = mutableListOf<String>()
    private var redirects = mutableListOf<String>()
    private val word = StringBuilder()
    private var inWord = false
    private var redirectNext = false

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
            // `$(…)`, backticks, `<(…)`, and `f()`, a function whose body runs whenever its name is called.
            c == '`' || next == '(' && (c == '$' || c == '<' || c == '>') || c == '(' && next == ')' -> false
            c == '\\' -> escape(next)
            c == '\'' -> single()
            c == '"' -> double()
            c == '<' || c == '>' -> redirect()
            else -> plain(c)
        }
    }

    /** A separator, whitespace, a comment, or a character of the current word. */
    private fun plain(c: Char): Boolean {
        when {
            c in SEPARATORS -> { endCommand(); i++ }
            c.isWhitespace() -> { endWord(); i++ }
            c == '#' && !inWord -> comment()
            else -> { word.append(c); inWord = true; i++ }
        }
        return true
    }

    /** `\x` is `x`; a backslash before a newline joins the lines. */
    private fun escape(next: Char?): Boolean {
        if (next != '\n') {
            word.append(next ?: '\\')
            inWord = true
        }
        i += 2
        return true
    }

    private fun single(): Boolean {
        val close = text.indexOf('\'', i + 1)
        if (close < 0) return false
        word.append(text, i + 1, close)
        inWord = true
        i = close + 1
        return true
    }

    /** Inside double quotes a backslash escapes only `$`, `` ` ``, `"`, `\` and a newline; substitutions still run. */
    private fun double(): Boolean {
        var j = i + 1
        var close = -1
        var substitution = false
        while (close < 0 && !substitution && j < text.length) {
            val c = text[j]
            val next = text.getOrNull(j + 1)
            when {
                c == '"' -> close = j
                c == '`' || c == '$' && next == '(' -> substitution = true
                c == '\\' && next != null && next in "$`\"\\\n" -> {
                    if (next != '\n') word.append(next)
                    j++
                }
                else -> word.append(c)
            }
            j++
        }
        if (close >= 0) {
            inWord = true
            i = close + 1
        }
        return close >= 0
    }

    /** `>`, `>>`, `<`, `<<`, `<>`, `>&`, `>|`: a file-descriptor number written just before belongs to it. */
    private fun redirect(): Boolean {
        if (inWord && word.all(Char::isDigit)) {
            word.clear()
            inWord = false
        } else {
            endWord()
        }
        while (i < text.length && text[i] in "<>&|-") i++
        redirectNext = true
        return true
    }

    private fun comment() {
        while (i < text.length && text[i] != '\n') i++
    }

    private fun endWord() {
        if (!inWord) return
        if (redirectNext) redirects += word.toString() else words += word.toString()
        redirectNext = false
        word.clear()
        inWord = false
    }

    private fun endCommand() {
        endWord()
        redirectNext = false
        if (words.isNotEmpty() || redirects.isNotEmpty()) commands += SimpleCommand(words, redirects)
        words = mutableListOf()
        redirects = mutableListOf()
    }

    private companion object {
        const val SEPARATORS = ";&|\n\r()"
    }
}
