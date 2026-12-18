package dev.locus.core.agent

/**
 * Perl's substitutions and transliterations (`s|http://|https://|g`, `s#a#b#`, `s{a}{b}`, `tr/a-z/A-Z/`,
 * `y/…/…/`), for [InlineMarkers]: their text is data, so it is emptied before markers are looked for, and
 * `perl -pi -e 's|http://|https://|g'` stays local. A substitution with the `e` flag runs its replacement
 * as code, so that part is kept. Only one that starts an expression counts (at the start, after `;`, `{`, `}`,
 * `(`, `,`, `=~` or `!~`), outside strings and quote-like operators (`"…"`, `q{…}`, `qq{…}`, `m/…/`), whose text
 * is kept, so an `s/` inside a string can't hide code after it. A delimiter that is a letter, a digit, a space,
 * `=`, `,`, `;`, `)` or a quote isn't read as one. One pass.
 */
internal object PerlText {
    fun empty(code: String): String = Reader(code).empty()

    /** One pass over [code]; a delimiter found missing after an index isn't searched for again after it. */
    private class Reader(private val code: String) {
        private val missing = mutableMapOf<Char, Int>()

        fun empty(): String {
            val out = StringBuilder(code.length)
            var i = 0
            while (i < code.length) {
                val quote = quoteEnd(i)
                val op = if (quote < 0) operator(code, i)?.takeIf { (name, _) -> name in SUBSTITUTIONS && statementStart(i) } else null
                val parts = op?.let { operands(it.second) }
                when {
                    // Strings and quote-like operators (`"…"`, `q{…}`, `m/…/`) are copied as they are: their text still counts.
                    quote >= 0 -> out.append(code, i, quote).also { i = quote }
                    op != null && parts != null -> i = substitution(op.first, parts, out)
                    else -> out.append(code[i]).also { i++ }
                }
            }
            return out.toString()
        }

        /** Writes the substitution or transliteration [name] as its name, and the replacement when `e` makes it code. */
        private fun substitution(name: String, parts: Pair<IntRange, Int>, out: StringBuilder): Int {
            val (replacement, end) = parts
            out.append(name).append(' ')
            if (name == "s" && 'e' in code.substring(end, flagsEnd(code, end))) out.append(code, replacement.first, replacement.last + 1).append(' ')
            return end
        }

        /** The index after a string or a quote-like operator that starts at [at], or -1 when none does. */
        private fun quoteEnd(at: Int): Int {
            val c = code[at]
            val op = operator(code, at)?.takeIf { it.first in QUOTES }
            val end = when {
                c == '"' || c == '\'' || c == '`' -> close(at, c)
                op != null -> close(op.second, PAIRS[code[op.second]] ?: code[op.second])
                else -> return -1
            }
            return if (end < 0) code.length else end + 1
        }

        /** Whether what comes before [at] (spaces skipped) starts an expression: the start, `;`, `{`, `}`, `(`, `,`, `=~` or `!~`. */
        private fun statementStart(at: Int): Boolean {
            var j = at - 1
            while (j >= 0 && code[j].isWhitespace()) j--
            return j < 0 || code[j] in ";{}(,~"
        }

        /** `s`, `tr` or `y` at [at] as an operator (not part of a word or a variable) followed by a delimiter: its name and the delimiter's index. */
        private fun operator(code: String, at: Int): Pair<String, Int>? {
            val name = OPERATORS.firstOrNull { code.startsWith(it, at) } ?: return null
            val before = code.getOrNull(at - 1)
            val delimiter = code.getOrNull(at + name.length)
            val word = before != null && (before.isLetterOrDigit() || before in "_$@%&")
            val delimits = delimiter != null && !delimiter.isLetterOrDigit() && !delimiter.isWhitespace() && delimiter !in NOT_DELIMITERS
            return if (!word && delimits) name to at + name.length else null
        }

        /**
         * The two parts from the delimiter at [open]: `/a/b/`, `|a|b|`, or with brackets `{a}{b}` (the second part may
         * have its own brackets, after spaces). The replacement's range and the index after the last delimiter; null
         * when they don't close.
         */
        private fun operands(open: Int): Pair<IntRange, Int>? {
            val opener = code[open]
            val bracket = PAIRS[opener]
            val first = close(open, bracket ?: opener)
            var second = first
            if (bracket != null && first >= 0) {
                second = first + 1
                while (second < code.length && code[second].isWhitespace()) second++
            }
            val secondOpener = code.getOrNull(second)
            val end = when {
                first < 0 || secondOpener == null -> -1
                bracket != null -> close(second, PAIRS[secondOpener] ?: secondOpener)
                else -> close(first, opener)
            }
            return if (end < 0) null else (second + 1 until end) to end + 1
        }

        /** The index of [closer] that ends the part opened at [open], escapes skipped; -1 when it doesn't close. */
        private fun close(open: Int, closer: Char): Int {
            if (open >= (missing[closer] ?: Int.MAX_VALUE)) return -1
            var j = open + 1
            while (j < code.length && code[j] != closer) j += if (code[j] == '\\') 2 else 1
            if (j >= code.length) missing[closer] = minOf(open, missing[closer] ?: open)
            return if (j < code.length) j else -1
        }
    }

    /** The index after the flags (`g`, `i`, `e`, `r`) that follow [from]. */
    private fun flagsEnd(code: String, from: Int): Int {
        var j = from
        while (j < code.length && code[j].isLetter()) j++
        return j
    }

    /** Longest first, so `qq` isn't read as `q`. */
    private val OPERATORS = listOf("tr", "qq", "qw", "qr", "qx", "s", "y", "q", "m")
    private val SUBSTITUTIONS = setOf("s", "tr", "y")
    private val QUOTES = setOf("q", "qq", "qw", "qr", "qx", "m")
    private const val NOT_DELIMITERS = "=,;)'\"_"
    private val PAIRS = mapOf('{' to '}', '(' to ')', '[' to ']', '<' to '>')
}
