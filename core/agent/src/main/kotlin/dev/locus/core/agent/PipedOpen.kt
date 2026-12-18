package dev.locus.core.agent

/**
 * A pipe opened as a file in inline code, for [InlineMarkers]: Perl's and Ruby's `open(F, "|cmd")`,
 * `open("cmd|")`, `open(my $f, "-|", "cmd")`, which run a program. Only a string that is `open`'s own
 * argument counts (`open(path).read().split("|")` doesn't). Each `open` is read at most [WINDOW]
 * characters ahead, so the scan is linear.
 */
internal object PipedOpen {
    fun any(code: String): Boolean {
        var from = 0
        var found = false
        while (!found) {
            val at = code.indexOf("open", from)
            if (at < 0) break
            val word = (at == 0 || !code[at - 1].isIdentifier()) && code.getOrNull(at + WORD.length)?.isIdentifier() != true
            found = word && pipe(code, at + WORD.length)
            from = at + WORD.length
        }
        return found
    }

    /** Whether the arguments of `open` that start at [start] hold a string that starts or ends with `|`. */
    private fun pipe(code: String, start: Int): Boolean {
        val end = (start + WINDOW).coerceAtMost(code.length)
        var i = start
        var depth = 0
        var found = false
        var done = false
        while (!found && !done && i < end) {
            val c = code[i]
            when {
                c == '"' || c == '\'' -> {
                    val close = close(code, i, end)
                    val text = code.substring(i + 1, close.coerceAtMost(end)).trim()
                    found = text.startsWith("|") || text.endsWith("|") || text == "-|" || text == "|-"
                    i = close
                }
                c == '(' -> depth++
                c == ')' -> if (depth <= 1) done = true else depth--
                c == ';' || c == '\n' -> done = true
            }
            i++
        }
        return found
    }

    /** The index of the quote that closes the one at [open], or [end]. */
    private fun close(code: String, open: Int, end: Int): Int {
        var j = open + 1
        while (j < end && code[j] != code[open]) j += if (code[j] == '\\') 2 else 1
        return j.coerceAtMost(end)
    }

    private fun Char.isIdentifier() = isLetterOrDigit() || this == '_'

    private const val WORD = "open"
    private const val WINDOW = 200
}
