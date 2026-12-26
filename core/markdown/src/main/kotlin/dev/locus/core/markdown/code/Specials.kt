package dev.locus.core.markdown.code

// The rules a table can't hold ([Special], [WordRule]): regexes, characters and what starts with `#`.

/** `/ab+c/gi` where a value can't stand before it, closed on its line; anything else is a division. */
internal val RegexLiteral = regex { _, frame -> !frame.afterValue }

/** Also `split /,/, line`, for languages whose calls need no brackets: with a space before the slash and none after it. */
internal val RegexArgument = regex { scanner, frame -> !frame.afterValue || followsName(scanner) }

private fun followsName(scanner: CodeScanner): Boolean {
    var start = scanner.at - 1
    if (scanner.charAt(start) != ' ' || scanner.charAt(scanner.at + 1) in " =") return false
    val end = start
    while (start > 0 && scanner.code[start - 1].let { it.isLetterOrDigit() || it in "_?!" }) start--
    return start < end && scanner.code[start].isLetter() && scanner.charAt(start - 1) !in "$@%"
}

private fun regex(starts: (CodeScanner, CodeFrame) -> Boolean) = Special { scanner, frame ->
    val at = scanner.at
    val next = scanner.charAt(at + 1)
    val possible = scanner.code[at] == '/' && at >= scanner.noRegexBefore && next != '/' && next != '*' && starts(scanner, frame)
    val end = if (possible) regexEnd(scanner) else -1
    if (possible && end < 0) scanner.noRegexBefore = scanner.lineEnd()
    if (end > 0) {
        frame.afterValue = true
        scanner.take(end, CodeRole.Text)
    }
    end > 0
}

/** The end of the regex literal at the scanner's position, its flags included; -1 when its line ends first. */
private fun regexEnd(scanner: CodeScanner): Int {
    var i = scanner.at + 1
    var inClass = false
    while (true) {
        when (scanner.charAt(i)) {
            '\n' -> return -1
            '\\' -> if (scanner.charAt(i + 1) != '\n') i++
            '[' -> inClass = true
            ']' -> inClass = false
            '/' -> if (!inClass) break
        }
        i++
    }
    i++
    while (scanner.charAt(i).isLetter()) i++
    return i
}

/** `'x'` and `'\n'`; a lone `'` is a Rust lifetime (`'a`) with [lifetimes], else just a mark. */
internal fun characters(lifetimes: Boolean) = Special { scanner, frame ->
    val at = scanner.at
    if (scanner.code[at] != '\'') return@Special false
    val end = characterEnd(scanner)
    when {
        end > 0 -> scanner.take(end, CodeRole.Text)
        lifetimes && frame.grammar.startsWord(scanner.charAt(at + 1)) -> {
            var i = at + 1
            while (i < scanner.limit && frame.grammar.inWord(scanner.code[i])) i++
            scanner.take(i, CodeRole.Metadata)
        }
        else -> scanner.at++
    }
    frame.afterValue = true
    true
}

private fun characterEnd(scanner: CodeScanner): Int {
    val first = scanner.at + 1
    val close = when {
        scanner.charAt(first) == '\\' && scanner.charAt(first + 1) != '\n' -> scanner.find("'", first + 2, minOf(first + LONGEST_CHARACTER, scanner.lineEnd(), scanner.limit))
        scanner.charAt(first).isHighSurrogate() -> first + 2
        else -> first + 1
    }
    return if (scanner.charAt(first) != '\'' && scanner.charAt(close) == '\'') close + 1 else -1
}

/** `'\u{10FFFF}'` without its quotes. */
private const val LONGEST_CHARACTER = 11

/** `#include <stdio.h>`, `#if`: C's preprocessor lines, and Swift's and C#'s. An `#error`'s or a `#region`'s words are plain. */
internal val Preprocessor = Special { scanner, _ ->
    val word = if (scanner.code[scanner.at] == '#') directive(scanner) else ""
    if (word.isNotEmpty()) {
        scanner.take(scanner.at + word.length, CodeRole.Keyword)
        when (word.drop(1).trim()) {
            "include", "import" -> scanner.angled()
            "error", "warning", "region", "endregion" -> scanner.at = minOf(scanner.lineEnd(), scanner.limit)
        }
    }
    word.isNotEmpty()
}

/** `#include` or `#  include` at the scanner's position, or nothing. */
private fun directive(scanner: CodeScanner): String {
    if (!scanner.allows(Place.LineStart)) return ""
    var i = scanner.at + 1
    while (scanner.charAt(i) == ' ') i++
    val name = i
    while (scanner.charAt(i).isLetter()) i++
    return if (i > name) scanner.code.substring(scanner.at, i) else ""
}

/** `<stdio.h>`. */
private fun CodeScanner.angled() {
    var i = at
    while (charAt(i) == ' ') i++
    val end = if (charAt(i) == '<') find(">", i, minOf(lineEnd(), limit)) else limit
    if (charAt(end) == '>') {
        at = i
        take(end + 1, CodeRole.Text)
    }
}

/** `#[derive(Debug)]`, `#![allow(…)]`: the mark and the name; what's in the brackets is code. */
internal val BracketAttribute = Special { scanner, frame ->
    val open = listOf("#[", "#![").firstOrNull { scanner.sees(it) }
    if (open != null) {
        var i = scanner.at + open.length
        while (i < scanner.limit && (frame.grammar.inWord(scanner.code[i]) || scanner.code[i] in ":\\")) i++
        scanner.take(i, CodeRole.Metadata)
    }
    open != null
}

/** Swift's `#available`, `#selector`. */
internal val HashWord = Special { scanner, frame ->
    val name = scanner.code[scanner.at] == '#' && frame.grammar.startsWord(scanner.charAt(scanner.at + 1))
    if (name) {
        var i = scanner.at + 1
        while (i < scanner.limit && frame.grammar.inWord(scanner.code[i])) i++
        scanner.take(i, CodeRole.Keyword)
    }
    name
}
