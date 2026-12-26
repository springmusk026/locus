package dev.locus.core.markdown.code

/**
 * Code in [grammar]: a whole file, or a part that ends at [close] (`}` for the code in a template literal, `>` for a tag's
 * type arguments, `?>` for PHP in a page).
 */
internal class CodeFrame(val grammar: Grammar, val close: String? = null) : Frame() {
    /** What [close]'s bracket pairs with, so that `${ {a: 1} }` ends at the right one. A file counts its braces. */
    private val opener: Char = if (close == ")") '(' else if (close == ">") '<' else '{'
    private val closer: Char = if (close == ")" || close == ">") close[0] else '}'

    /** The brackets open at this point. */
    var depth = 0
        private set

    /** The last thing was a value (a name, a number, a closing bracket), so `/` divides and `<` compares. */
    var afterValue = false

    /** After a `:` and before the `;` or brace that ends it: a CSS value. */
    var afterColon = false
        private set

    /** What a language's own rules have open here and [depth] doesn't count: YAML's brackets, a shell's `case`. */
    var nesting = 0

    /** Bodies of the heredocs opened on this line, by their closing words. They start on the next. */
    val heredocs = ArrayDeque<String>()

    override fun step(scanner: CodeScanner) {
        val c = scanner.code[scanner.at]
        when {
            c == '\n' -> newLine(scanner)
            c <= ' ' -> scanner.at++
            closes(scanner, c) -> scanner.close()
            grammar.opensWith(c) && opens(scanner) -> Unit
            grammar.startsWord(c) -> word(scanner)
            c.isDigit() -> { scanner.number(grammar.numberPart); afterValue = true }
            else -> symbol(scanner, c)
        }
    }

    private fun newLine(scanner: CodeScanner) {
        scanner.at++
        while (heredocs.isNotEmpty()) scanner.take(heredocEnd(scanner, heredocs.removeFirst()), CodeRole.Text)
    }

    /** At this code's own end: takes it. */
    private fun closes(scanner: CodeScanner, c: Char): Boolean {
        // A bracket ends it only once those opened in it are closed; `?>` always does.
        val end = close?.takeIf { depth == 0 && nesting == 0 && !isArrow(scanner, c) || it.length > 1 }
        if (end == null || c != end[0] || !scanner.sees(end)) return false
        scanner.take(scanner.at + end.length, if (end.length == 1) CodeRole.Mark else CodeRole.Metadata)
        return true
    }

    /** The `>` of `=>`. */
    private fun isArrow(scanner: CodeScanner, c: Char): Boolean = c == '>' && scanner.charAt(scanner.at - 1) == '='

    private fun opens(scanner: CodeScanner): Boolean =
        grammar.specials.any { it.tries(scanner, this) } || grammar.comments.any { scanner.comment(it, close) } || quoted(scanner, grammar.quotes)

    /** Opens the first of [quotes] that starts here. */
    private fun quoted(scanner: CodeScanner, quotes: List<Quote>): Boolean {
        val quote = quotes.firstOrNull { scanner.sees(it.open) }?.takeIf { grammar.quoteStarts?.invoke(scanner, this) != false }
        if (quote != null) open(scanner, quote)
        return quote != null
    }

    /** Opens [quote], whose first characters are at the scanner's position. */
    fun open(scanner: CodeScanner, quote: Quote) {
        afterValue = true
        val frame = QuoteFrame(quote, grammar)
        if (quote.lines) scanner.open(frame) else scanner.openInLine(frame)
        scanner.take(scanner.at + quote.open.length, quote.role)
    }

    private fun word(scanner: CodeScanner) {
        val code = scanner.code
        val start = scanner.at
        var end = start + 1
        while (end < scanner.limit && grammar.inWord(code[end])) end++
        if (grammar.wordRule?.tries(scanner, this, end) == true) return
        if (prefix(scanner, start, end)) return
        val word = if (end - start <= grammar.longestKeyword) code.substring(start, end).let { if (grammar.ignoreCase) it.lowercase() else it } else ""
        val keyword = word in grammar.keywords && !isMember(code, start, word)
        afterValue = !keyword || word in VALUE_WORDS
        scanner.take(end, if (keyword) CodeRole.Keyword else null)
    }

    /** `f"…"`: the word belongs to the string after it. */
    private fun prefix(scanner: CodeScanner, start: Int, end: Int): Boolean {
        val possible = grammar.prefixed.isNotEmpty() && end - start <= LONGEST_PREFIX && grammar.opensWith(scanner.charAt(end))
        val quotes = if (possible) grammar.prefixed[scanner.code.substring(start, end).lowercase()].orEmpty() else emptyList()
        val found = quotes.any { scanner.sees(it.open, end) }
        if (found) scanner.take(end, CodeRole.Text)
        return found && quoted(scanner, quotes)
    }

    private fun symbol(scanner: CodeScanner, c: Char) {
        when {
            c == '\\' && grammar.escapes && scanner.charAt(scanner.at + 1) != '\n' -> scanner.at += 2
            c == '@' && startsAnnotation(scanner, grammar) -> annotation(scanner, grammar)
            else -> mark(scanner, c)
        }
    }

    private fun mark(scanner: CodeScanner, c: Char) {
        when (c) {
            opener -> depth++
            closer -> if (depth > 0 && !isArrow(scanner, c)) depth--
        }
        afterColon = if (c == ':') true else afterColon && c != ';' && c != '{' && c != '}'
        afterValue = c == ')' || c == ']' || c == '}' || c > '~'
        scanner.take(scanner.at + 1, grammar.roleOf(c))
    }

    private companion object {
        const val LONGEST_PREFIX = 3
        val VALUE_WORDS = words("this self super true false null nil None True False undefined NaN Infinity end __FILE__ __LINE__")
    }
}

/** `promise.default` is a member's name, `0..end` isn't; Java's `Foo.class` is the keyword. */
private fun isMember(code: CharSequence, start: Int, word: String): Boolean =
    start > 0 && code[start - 1] == '.' && (start < 2 || code[start - 2] != '.') && word != "class"

/** An `@` before a name, and not in an address (`me@home`). */
private fun startsAnnotation(scanner: CodeScanner, grammar: Grammar): Boolean =
    grammar.annotations && !grammar.inWord(scanner.charAt(scanner.at - 1)) && grammar.startsWord(scanner.charAt(scanner.at + 1))

/** `@app.route`. */
private fun annotation(scanner: CodeScanner, grammar: Grammar) {
    val end = scanner.past(scanner.at + 1) { i -> grammar.inWord(scanner.code[i]) || scanner.code[i] == '.' && grammar.startsWord(scanner.charAt(i + 1)) }
    scanner.take(end, CodeRole.Metadata)
}

/** The first place from [from] on, up to the limit, where [test] fails. */
internal inline fun CodeScanner.past(from: Int, test: (Int) -> Boolean): Int {
    var i = from
    while (i < limit && test(i)) i++
    return i
}

/** Takes the comment [rule] describes, if it starts here, in code that ends at [close]. */
internal fun CodeScanner.comment(rule: Comment, close: String?): Boolean {
    val body = at + rule.open.length
    // A line comment in a string's code would take the string's end with it; there `#` is a format (f"{n:#x}").
    val starts = sees(rule.open, ignoreCase = rule.ignoreCase) && (rule.unless == null || charAt(body) != rule.unless) &&
        allows(rule.place) && (rule.close != null || !inLine)
    if (starts) take(if (rule.close == null) lineCommentEnd(close) else blockEnd(this, body, rule.open, rule.close, rule.nested), CodeRole.Comment)
    return starts
}

/** `// note ?>` ends the PHP too. */
private fun CodeScanner.lineCommentEnd(close: String?): Int {
    val line = minOf(lineEnd(), limit)
    return if (close != null && close.length > 1) find(close, at, line) else line
}

private fun CodeScanner.number(extra: String) {
    var i = at + 1
    while (i < limit && inNumber(at, i, extra)) i++
    take(i, CodeRole.Literal)
}

/** Whether the character at [i] still belongs to the number that starts at [start]. */
private fun CodeScanner.inNumber(start: Int, i: Int, extra: String): Boolean {
    val c = code[i]
    return when {
        c.isLetterOrDigit() || c == '_' -> true
        c == '.' -> charAt(i + 1).isDigit() && code[i - 1] != '.'
        // 1e-5, but not 0xe-5.
        c == '-' || c == '+' -> code[i - 1].lowercaseChar() == 'e' && charAt(i + 1).isDigit() && charAt(start + 1).lowercaseChar() != 'x'
        // C++'s 1'000'000, CSS's 50%.
        else -> extra.indexOf(c) >= 0 && (c != '\'' || charAt(i + 1).isLetterOrDigit())
    }
}

/** Whether a mark at the scanner's position is where [place] says. */
internal fun CodeScanner.allows(place: Place): Boolean = when (place) {
    Place.Anywhere -> true
    Place.WordStart -> at == 0 || code[at - 1].let { it <= ' ' || it in ";|&()" }
    Place.LineStart -> before(at) == '\n'
    Place.FirstColumn -> at == 0 || code[at - 1] == '\n'
}

/** Where the comment whose text starts at [from] ends, its [close] included; the scanner's limit when it isn't closed. */
internal fun blockEnd(scanner: CodeScanner, from: Int, open: String, close: String, nested: Boolean): Int {
    var depth = 1
    var i = from
    while (i < scanner.limit) {
        when {
            scanner.code[i] == close[0] && scanner.sees(close, i) -> {
                i += close.length
                if (--depth == 0) return i
            }
            nested && scanner.code[i] == open[0] && scanner.sees(open, i) -> {
                i += open.length
                depth++
            }
            else -> i++
        }
    }
    return scanner.limit
}

/** A string, up to its closing quote; code in its [Quote.holes] opens a frame of its own. */
internal class QuoteFrame(private val quote: Quote, private val grammar: Grammar) : Frame() {
    override fun step(scanner: CodeScanner) {
        var i = scanner.at
        while (i < scanner.limit) {
            if (quote.stopsAt(scanner.code[i])) {
                val hole = quote.holes.firstOrNull { scanner.sees(it.open, i) }
                val skip = skipAt(scanner, i, hole)
                when {
                    skip > 0 -> i += skip - 1
                    hole != null -> return enter(scanner, i, hole)
                    scanner.sees(quote.close, i) -> {
                        scanner.take(i + quote.close.length, quote.role)
                        return scanner.close()
                    }
                }
            }
            i++
        }
        scanner.take(scanner.limit, quote.role)
        if (i > scanner.limit && scanner.limit < scanner.end) scanner.continueLine()
    }

    /** How many characters from [i] are plain text whatever they look like, 0 for none. */
    private fun skipAt(scanner: CodeScanner, i: Int, hole: Hole?): Int = when {
        hole != null -> if (hole.literalTwice && scanner.sees(hole.open + hole.open, i)) hole.open.length * 2 else 0
        scanner.code[i] == quote.escape.mark -> 2
        quote.escape == Escape.Sql && scanner.code[i] == '\\' -> if (scanner.sees(quote.close, i + 1) && scanner.charAt(i + 2).isLetterOrDigit()) 2 else 1
        quote.escape != Escape.Doubled && quote.escape != Escape.Sql -> 0
        else -> if (scanner.sees(quote.close + quote.close, i)) quote.close.length * 2 else 0
    }

    private fun enter(scanner: CodeScanner, at: Int, hole: Hole) {
        scanner.take(at, quote.role)
        scanner.take(at + hole.open.length, if (hole.close.length == 1) CodeRole.Mark else CodeRole.Metadata)
        scanner.open(CodeFrame(hole.grammar?.invoke() ?: grammar, hole.close))
    }
}
