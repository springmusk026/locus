package dev.locus.core.markdown.code

// Perl's, Ruby's and Elixir's quotes, with a delimiter of the writer's choice.

/** Perl's own quotes: `qw(a b)`, `m{…}x`, `s/a/b/g`, `tr/a-z/A-Z/`. */
internal val PerlQuote = WordRule { scanner, frame, end ->
    val word = scanner.code.substring(scanner.at, minOf(end, scanner.at + 3))
    val parts = if (end - scanner.at > 2) 0 else PERL_QUOTES[word] ?: 0
    val sigil = scanner.at > 0 && scanner.code[scanner.at - 1] in "$@%&>{-"
    val close = if (parts == 0 || sigil || scanner.charAt(end) !in "/{([<|!~\"'") -1 else delimitedEnd(scanner, end, parts, word[0] == 'q' && word != "qr")
    if (close > 0) {
        frame.afterValue = true
        scanner.take(close, CodeRole.Text)
    }
    close > 0
}

private val PERL_QUOTES = mapOf("q" to 1, "qq" to 1, "qw" to 1, "qr" to 1, "m" to 1, "s" to 2, "tr" to 2, "y" to 2)

/** Perl's documentation, from `=pod` or `=head1` in the first column to `=cut`. */
internal val PerlPod = Special { scanner, _ ->
    val pod = scanner.code[scanner.at] == '=' && scanner.allows(Place.FirstColumn) && scanner.charAt(scanner.at + 1).isLetter()
    if (pod) scanner.take(blockEnd(scanner, scanner.at + 1, "=", "\n=cut", nested = false), CodeRole.Comment)
    pod
}

/** Perl's `$"`, `$'` and `$/`: variables, whose quote opens nothing. */
internal val PerlVariable = Special { scanner, frame ->
    val variable = scanner.code[scanner.at] == '$' && scanner.charAt(scanner.at + 1) in "\"'`/&;,"
    if (variable) {
        scanner.at += 2
        frame.afterValue = true
    }
    variable
}

/** Ruby's `%w[a b]`, `%q(…)`, `%(…)`. */
internal val RubyPercent = Special { scanner, frame ->
    val at = scanner.at
    val kind = if (scanner.charAt(at + 1).isLetter()) 1 else 0
    val open = scanner.charAt(at + 1 + kind)
    val possible = scanner.code[at] == '%' && !frame.afterValue && open in "[({<|!" && (kind == 0 || scanner.charAt(at + 1) in "wWiIqQrxs")
    val end = if (possible) delimitedEnd(scanner, at + 1 + kind, parts = 1, lines = false) else -1
    if (end > 0) {
        frame.afterValue = true
        scanner.take(end, CodeRole.Text)
    }
    end > 0
}

/** Elixir's `~r/…/i`, `~w(a b)a` and `~H"""`. */
internal val ElixirSigil = Special { scanner, frame ->
    val at = scanner.at
    val open = scanner.past(at + 1) { scanner.code[it].isLetter() }
    val named = scanner.code[at] == '~' && open > at + 1
    val lines = if (named) listOf("\"\"\"", "'''").firstOrNull { scanner.sees(it, open) } else null
    val end = if (named && lines == null && scanner.charAt(open) in "/|\"'([{<") delimitedEnd(scanner, open, parts = 1, lines = false) else -1
    if (lines != null) frame.open(scanner, Quote(scanner.code.substring(at, open) + lines, lines, lines = true))
    if (end > 0) {
        frame.afterValue = true
        scanner.take(end, CodeRole.Text)
    }
    lines != null || end > 0
}

/**
 * The end of a text (or two, with [parts]) between the delimiter at [open] and its partner, and the letters after it.
 * Brackets nest and may span lines; other delimiters must close on their line unless [lines]. -1 when it doesn't end.
 */
private fun delimitedEnd(scanner: CodeScanner, open: Int, parts: Int, lines: Boolean): Int {
    val first = scanner.charAt(open)
    val partner = "()[]{}<>".let { pairs -> pairs.indexOf(first).let { if (it < 0) first else pairs[it + 1] } }
    val brackets = partner != first
    val until = if (brackets || lines) scanner.limit else minOf(scanner.lineEnd(), scanner.limit)
    var i = partnerOf(scanner, open + 1, until, first, partner)
    if (parts > 1) {
        // s{a} {b} opens again, s/a/b/ shares the one in the middle.
        val second = if (brackets) scanner.past(i + 1) { scanner.code[it] <= ' ' } else i
        i = partnerOf(scanner, second + 1, until, first, partner)
    }
    return when {
        i < until -> scanner.past(i + 1) { scanner.code[it].isLetter() }
        brackets || lines -> until
        else -> -1
    }
}

/** Where [partner] closes what [first] opened before [from], or [until]. */
private fun partnerOf(scanner: CodeScanner, from: Int, until: Int, first: Char, partner: Char): Int {
    var depth = 0
    var i = from
    while (i < until) {
        when (scanner.code[i]) {
            '\\' -> i++
            partner -> if (depth-- == 0) return i
            first -> depth++
        }
        i++
    }
    return until
}
