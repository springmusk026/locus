package dev.locus.core.agent

/**
 * Whether a sed script runs a program or writes a file, for [InlineCode]: GNU sed's `e` command
 * (`1e curl …`), the `e` and `w` flags of `s///` (`s/x/y/e`), and the `w` and `W` commands, which can write
 * a script or a git hook that runs later. Approximate: it reads addresses, `s` and `y` with their own
 * delimiters and escapes, and skips any other command to the next `;`, newline or brace, which can only
 * find more. A bracket expression holding the delimiter (`s/[/]/x/`) can be misread; a script from a file
 * (`sed -f x.sed`) isn't read.
 */
internal object SedScript {
    fun runsProgram(script: String): Boolean {
        var i = 0
        var runs = false
        while (!runs && i < script.length) {
            i = address(script, i)
            val c = script.getOrNull(i) ?: break
            when (c) {
                'e', 'w', 'W' -> runs = true
                's' -> {
                    val end = parts(script, i, 2)
                    val flags = script.substring(end, toEnd(script, end))
                    runs = 'e' in flags || 'w' in flags
                    i = end + flags.length
                }
                'y' -> i = parts(script, i, 2)
                else -> i = toEnd(script, i + 1)
            }
        }
        return runs
    }

    /** Skips separators and an address (`3`, `$`, `/re/I`, `\%re%`, `1,+2`, `0~4`, `!`) from [start]. */
    private fun address(s: String, start: Int): Int {
        var i = start
        var more = true
        while (more && i < s.length) {
            val c = s[i]
            i = when {
                skippable(c) || regexFlag(s, i, start) -> i + 1
                c == '/' -> regexEnd(s, i, '/')
                c == '\\' && i + 1 < s.length -> regexEnd(s, i + 1, s[i + 1])
                else -> i.also { more = false }
            }
        }
        return i
    }

    /** Separators, line numbers, `$`, ranges and steps (`,`, `~`, `+`), `!`, braces. */
    private fun skippable(c: Char) = c.isDigit() || c.isWhitespace() || c in "$,~+!;{}"

    /** `I` or `M` straight after an address's closing delimiter (`/re/I`). */
    private fun regexFlag(s: String, i: Int, start: Int) = (s[i] == 'I' || s[i] == 'M') && i > start && !s[i - 1].isLetterOrDigit()

    /** The index after the [count] delimited parts of the `s` or `y` command at [at] (`s/a/b/` → after the last `/`). */
    private fun parts(s: String, at: Int, count: Int): Int {
        val delimiter = s.getOrNull(at + 1) ?: return s.length
        var i = at + 1
        repeat(count) { i = regexEnd(s, i, delimiter) - 1 }
        return (i + 1).coerceAtMost(s.length)
    }

    /** The index after the part that ends with [delimiter], starting at the delimiter at [open]. */
    private fun regexEnd(s: String, open: Int, delimiter: Char): Int {
        var i = open + 1
        while (i < s.length && s[i] != delimiter) i += if (s[i] == '\\') 2 else 1
        return (i + 1).coerceAtMost(s.length)
    }

    /** The index of the next command separator (`;`, newline, `}`) from [from], or the end. */
    private fun toEnd(s: String, from: Int): Int {
        var i = from
        while (i < s.length && s[i] !in ";\n}") i++
        return i
    }
}
