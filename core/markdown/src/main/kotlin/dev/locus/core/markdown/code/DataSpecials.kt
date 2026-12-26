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
