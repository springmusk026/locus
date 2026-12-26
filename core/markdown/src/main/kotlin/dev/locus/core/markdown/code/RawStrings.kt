package dev.locus.core.markdown.code

// Strings that end where their beginning says, and heredocs.

/** A string whose closing mark depends on its opening one: opens the quote [quoteOf] finds at the scanner's position. */
internal fun counted(quoteOf: (CodeScanner) -> Quote?) = Special { scanner, frame ->
    val quote = quoteOf(scanner)
    if (quote != null) frame.open(scanner, quote)
    quote != null
}

/** Swift's `#"…"#`, with as many `#` as it likes. */
internal val SwiftRaw = counted { scanner ->
    val hashes = if (scanner.charAt(scanner.at - 1) == '#') "" else scanner.run('#', scanner.at)
    val quote = if (scanner.sees("\"\"\"", scanner.at + hashes.length)) "\"\"\"" else "\""
    if (hashes.isEmpty() || !scanner.sees(quote, scanner.at + hashes.length)) null
    else Quote(hashes + quote, quote + hashes, lines = quote.length > 1, escape = Escape.None, holes = listOf(Hole("\\$hashes(", ")")))
}

/** Lua's `[[…]]` and `[==[…]==]`. */
internal val LuaLong = counted { scanner -> luaBracket(scanner, scanner.at)?.let { Quote(it, it.replace('[', ']'), lines = true, escape = Escape.None) } }

/** Lua's `--[[ … ]]`. */
internal val LuaComment = Special { scanner, _ ->
    val open = if (scanner.sees("--[")) luaBracket(scanner, scanner.at + 2) else null
    if (open != null) scanner.take(blockEnd(scanner, scanner.at + 2 + open.length, open, open.replace('[', ']'), nested = false), CodeRole.Comment)
    open != null
}

private fun luaBracket(scanner: CodeScanner, at: Int): String? {
    if (scanner.charAt(at) != '[') return null
    val level = scanner.run('=', at + 1)
    return if (scanner.charAt(at + 1 + level.length) == '[') "[$level[" else null
}

/** As many [c] as stand together from [from] on. */
private fun CodeScanner.run(c: Char, from: Int): String {
    var i = from
    while (i < limit && code[i] == c) i++
    return code.substring(from, i)
}

/** Rust's `r"…"`, `br##"…"##`. */
internal val RustRaw = WordRule { scanner, frame, _ ->
    val prefix = RUST_RAW.firstOrNull { scanner.sees(it) }
    val hashes = if (prefix == null) "" else scanner.run('#', scanner.at + prefix.length)
    val raw = prefix != null && scanner.sees("\"", scanner.at + prefix.length + hashes.length)
    if (raw) frame.open(scanner, Quote("$prefix$hashes\"", "\"$hashes", lines = true, escape = Escape.None))
    raw
}

private val RUST_RAW = listOf("r", "br", "cr")

/** C++'s `R"tag(…)tag"`. */
internal val CppRaw = WordRule { scanner, frame, end ->
    val raw = scanner.code[end - 1] == 'R' && end - scanner.at <= 3 && scanner.charAt(end) == '"'
    val bracket = if (raw) scanner.find("(", end, minOf(end + 18, scanner.limit)) else end
    val tag = scanner.code.substring(minOf(end + 1, bracket), bracket)
    val found = raw && scanner.charAt(bracket) == '(' && tag.none { it <= ' ' || it == '"' }
    if (found) frame.open(scanner, Quote(scanner.code.substring(scanner.at, bracket + 1), ")$tag\"", lines = true, escape = Escape.None))
    found
}

/**
 * `<<EOF` and its kin: the word that ends the text that starts on the next line. [mark] is what a language writes;
 * [strict] ones, where `<<` also shifts or appends, need the word in capitals or quoted, and right after the mark.
 */
internal fun heredoc(mark: String = "<<", strict: Boolean = false) = Special { scanner, frame ->
    val word = if (scanner.sees(mark) && scanner.charAt(scanner.at - 1) != '<' && !scanner.inLine) heredocWord(scanner, mark, strict) else null
    if (word != null) {
        scanner.take(scanner.at + mark.length, CodeRole.Mark)
        scanner.take(word.last + 1, CodeRole.Text)
        frame.heredocs += scanner.code.substring(word).trim { !it.isLetterOrDigit() && it != '_' }
    }
    word != null
}

/** Where a heredoc's word is, with its quotes and the `-` or `~` before it; null when this isn't one. */
private fun heredocWord(scanner: CodeScanner, mark: String, strict: Boolean): IntRange? {
    val from = scanner.at + mark.length
    val dashed = if (scanner.charAt(from) in "-~") from + 1 else from
    val open = if (strict) dashed else scanner.past(dashed) { scanner.code[it] == ' ' }
    val quoted = scanner.charAt(open) in "'\"\\"
    val name = if (quoted) open + 1 else open
    val nameEnd = scanner.past(name) { scanner.code[it].isLetterOrDigit() || scanner.code[it] == '_' }
    val end = if (quoted && scanner.charAt(nameEnd) in "'\"") nameEnd + 1 else nameEnd
    // $((1 << bits)) is a shift.
    val shift = !strict && scanner.charAt(scanner.past(end) { scanner.code[it] == ' ' }) == ')'
    return if (!shift && namesHeredoc(scanner.charAt(name), anyCase = !strict || quoted)) from until end else null
}

private fun namesHeredoc(first: Char, anyCase: Boolean): Boolean = (first == '_' || first.isLetter()) && (anyCase || first.isUpperCase())

/** The end of the line that holds only [word] (and what may follow it: `EOT;`), from the scanner's position. */
internal fun heredocEnd(scanner: CodeScanner, word: String): Int {
    var line = scanner.at
    while (line < scanner.limit) {
        val end = scanner.find("\n", line)
        var i = line
        while (scanner.charAt(i) == ' ' || scanner.charAt(i) == '\t') i++
        if (scanner.sees(word, i) && scanner.charAt(i + word.length).let { it <= ' ' || it in ";,)" }) return i + word.length
        line = end + 1
    }
    return scanner.limit
}
