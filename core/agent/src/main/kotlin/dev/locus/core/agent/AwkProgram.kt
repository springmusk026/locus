package dev.locus.core.agent

/**
 * Whether an awk program runs another program, for [InlineCode]: `system(`, a pipe (`print | "sh"`,
 * `"date" | getline`, `|&`), or source or an extension it loads (`@load`, `@include`). The program is read
 * with its string literals (escapes included), regular-expression literals and comments emptied first, and
 * `||` (a logical or) dropped: what `|` is left is always a pipe, since awk has no other. A `/` starts a
 * regular expression where awk reads one (at the start, after `(`, `,`, `{`, `}`, `;`, `!`, `~`, `&`, `|` or a
 * newline; one that doesn't close takes the rest of its line), and is a division anywhere else. A variable in the program (`awk "$P"`) can't be read. One pass.
 */
internal object AwkProgram {
    fun runs(program: String): Boolean {
        if (ShellText.VAR in program || ShellText.MARK in program) return true
        val code = empty(program).replace("||", "  ")
        return '|' in code || SYSTEM.containsMatchIn(code) || "@load" in code || "@include" in code
    }

    /** [program] with the contents of its strings, regular expressions and comments removed. */
    private fun empty(program: String): String {
        val out = StringBuilder(program.length)
        var i = 0
        var last = '\n'
        while (i < program.length) {
            val c = program[i]
            val regex = if (c == '/' && last in REGEX_AFTER) regexEnd(program, i) else -1
            when {
                c == '"' -> { out.append("\"\""); i = stringEnd(program, i); last = '"' }
                regex > 0 -> { out.append("//"); i = regex; last = '/' }
                c == '#' -> i = program.indexOf('\n', i).let { if (it < 0) program.length else it }
                else -> {
                    out.append(c)
                    if (c == '\n' || !c.isWhitespace()) last = c
                    i++
                }
            }
        }
        return out.toString()
    }

    /** The index after the string that opens at [open] (the end when it isn't closed). */
    private fun stringEnd(s: String, open: Int): Int {
        var j = open + 1
        while (j < s.length && s[j] != '"') j += if (s[j] == '\\') 2 else 1
        return (j + 1).coerceAtMost(s.length)
    }

    /**
     * The index after the regular expression that opens at [open]. One that doesn't close on its line takes the
     * rest of the line (awk can't run such a program), so every character is scanned once.
     */
    private fun regexEnd(s: String, open: Int): Int {
        var j = open + 1
        var bracket = false
        var end = -1
        while (end < 0 && j < s.length && s[j] != '\n') {
            when {
                s[j] == '\\' -> j++
                s[j] == '[' -> bracket = true
                s[j] == ']' -> bracket = false
                s[j] == '/' && !bracket -> end = j + 1
            }
            j++
        }
        return if (end < 0) j.coerceAtMost(s.length) else end
    }

    private const val REGEX_AFTER = "\n({,;!~&|}"
    private val SYSTEM = Regex("system\\s*\\(")
}
