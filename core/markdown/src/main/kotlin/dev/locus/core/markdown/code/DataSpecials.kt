package dev.locus.core.markdown.code

// Rules for settings, data and stylesheets.

/**
 * The name before one of [separators] at the start of a line, in settings and data: `name: value`, `name = value`. With
 * [spaced], a space or the line's end must follow (`http://…` in YAML is no key). [lists]: `- ` may stand before it.
 */
internal fun keys(separators: String, spaced: Boolean = false, lists: Boolean = false) = WordRule { scanner, frame, end ->
    var i = if (startsLine(scanner, lists)) scanner.at else Int.MAX_VALUE
    while (i < scanner.limit && scanner.code[i] !in separators && scanner.code[i] !in "\n#\"'") i++
    val found = i < scanner.limit && scanner.code[i] in separators && (!spaced || scanner.charAt(i + 1) <= ' ')
    if (found) {
        while (scanner.code[i - 1] <= ' ') i--
        scanner.take(maxOf(i, end), CodeRole.Attribute)
        frame.afterValue = true
    }
    found
}

private fun startsLine(scanner: CodeScanner, lists: Boolean): Boolean {
    var i = scanner.at - 1
    while (i >= 0 && indents(scanner.code[i], lists)) i--
    return i < 0 || scanner.code[i] == '\n'
}

private fun indents(c: Char, lists: Boolean): Boolean = c == ' ' || c == '\t' || lists && c in "-?"

/** A quote after one of [marks], or at the line's start. */
internal fun after(marks: String): (CodeScanner, CodeFrame) -> Boolean = { scanner, _ -> scanner.before(scanner.at).let { it == '\n' || it in marks } }

/** Whether a YAML value may start at the scanner's position; in `Say, 'tis fine` and `really? 'tis` none does. */
internal fun startsYamlValue(scanner: CodeScanner, frame: CodeFrame): Boolean {
    val before = scanner.before(scanner.at)
    return before == ':' || frame.nesting > 0 && before in "[{," || startsLine(scanner, lists = true)
}

/** YAML's `[a, b]` and `{a: b}`, which may span lines. A bracket in the middle of a text opens nothing. */
internal val YamlBracket = Special { scanner, frame ->
    val c = scanner.code[scanner.at]
    val opens = c == '[' || c == '{'
    val closes = c == ']' || c == '}'
    if (opens && (frame.nesting > 0 || startsYamlValue(scanner, frame))) frame.nesting++
    if (closes && frame.nesting > 0) frame.nesting--
    if (opens || closes) scanner.take(scanner.at + 1, CodeRole.Mark)
    opens || closes
}

/**
 * YAML's `key: |` and `- >-`: the lines after it, as long as they stand further in than the key or the dash, are plain
 * text, whatever quotes they hold. Blank lines belong to it.
 */
internal val YamlBlock = Special { scanner, frame ->
    val parent = if (scanner.code[scanner.at] in "|>" && frame.nesting == 0) scanner.blockParent() else -1
    val header = if (parent >= 0) scanner.blockHeaderEnd() else -1
    if (header >= 0) {
        val body = scanner.blockBodyEnd(scanner.columnOf(parent))
        scanner.take(header, CodeRole.Mark)
        scanner.take(scanner.past(scanner.at) { scanner.code[it] in " \t" }, null)
        scanner.take(scanner.lineEnd(), CodeRole.Comment)
        scanner.take(body, null)
    }
    header >= 0
}

/** Where the `:` or dash before the scanner's position is, with only tags and anchors (`!Sub`, `&a`) between; else -1. */
private fun CodeScanner.blockParent(): Int {
    var i = at
    do {
        val end = i
        while (i > 0 && (code[i - 1] == ' ' || code[i - 1] == '\t')) i--
        val word = i
        while (word < end && i > 0 && code[i - 1] > ' ') i--
        val property = i < word && code[i] in "!&"
        if (!property) i = word
    } while (property)
    return if (i < at && i > 0 && code[i - 1] in ":-?") i - 1 else -1
}

/** Where the mark and its `+`, `-` or digit end, if only a comment follows on the line; else -1. */
private fun CodeScanner.blockHeaderEnd(): Int {
    val end = past(at + 1) { i -> i <= at + 2 && (code[i] in "+-" || code[i] in '1'..'9') }
    val next = past(end) { i -> code[i] <= ' ' && code[i] != '\n' }
    return if (charAt(next) == '\n' || next > end && code[next] == '#') end else -1
}

/** How far in the key stands that the `:` at [mark] ends, or the dash at [mark]. */
private fun CodeScanner.columnOf(mark: Int): Int {
    var start = mark
    while (start > 0 && code[start - 1] != '\n') start--
    return (if (code[mark] == ':') past(start) { indents(code[it], lists = true) } else mark) - start
}

/** The end of the last line, from the next one on, that is blank or stands further in than [column]. */
private fun CodeScanner.blockBodyEnd(column: Int): Int {
    var end = lineEnd()
    while (end < limit) {
        val text = past(end + 1) { code[it] <= ' ' && code[it] != '\n' }
        if (charAt(text) != '\n' && text - end - 1 <= column) return end
        end = past(text) { code[it] != '\n' }
    }
    return end
}

/** TOML's and an INI file's `[section]`, which start their line. */
internal val Section = Special { scanner, _ ->
    val at = scanner.at
    val section = scanner.code[at] == '[' && (at == 0 || scanner.code[at - 1] == '\n')
    if (section) scanner.take(minOf(scanner.find("]", at, scanner.lineEnd()) + 1, scanner.lineEnd()), CodeRole.Metadata)
    section
}

/** `#fff` and `#1a2b3c80` in a value; elsewhere `#add` is an id. */
internal val HexColour = Special { scanner, frame ->
    var i = scanner.at + 1
    while (scanner.charAt(i).let { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) i++
    val found = scanner.code[scanner.at] == '#' && frame.afterColon && i - scanner.at - 1 in HEX_LENGTHS && !frame.grammar.inWord(scanner.charAt(i))
    if (found) scanner.take(i, CodeRole.Literal)
    found
}

private val HEX_LENGTHS = setOf(3, 4, 6, 8)

/** A CSS property (`color:` between braces), and `url(…)` without quotes, whose `//` is no comment. */
internal val CssWord = WordRule { scanner, frame, end ->
    var after = end
    while (scanner.charAt(after) == ' ') after++
    val url = end - scanner.at == 3 && scanner.sees("url(", ignoreCase = true) && scanner.charAt(end + 1) !in "'\""
    val property = !url && frame.depth > 0 && !frame.afterColon && scanner.charAt(after) == ':' && !scanner.isSelector(after)
    if (url) {
        scanner.at = end
        scanner.take(end + 1, CodeRole.Mark)
        scanner.take(scanner.find(")", scanner.at, minOf(scanner.lineEnd(), scanner.limit)), CodeRole.Text)
    }
    if (property) scanner.take(end, CodeRole.Attribute)
    url || property
}

/** Whether a rule's `{` comes before the end of a declaration: in `a:hover {`, `a` is no property. */
private fun CodeScanner.isSelector(from: Int): Boolean {
    var i = from
    while (i < from + LONGEST_SELECTOR && !endsDeclaration(i)) i++
    return charAt(i) == '{'
}

/** `;`, a brace or the line's end, but not the brace of Sass's `#{…}`. */
private fun CodeScanner.endsDeclaration(i: Int): Boolean = charAt(i) in ";{}\n" && !(charAt(i) == '{' && charAt(i - 1) == '#')

private const val LONGEST_SELECTOR = 200
