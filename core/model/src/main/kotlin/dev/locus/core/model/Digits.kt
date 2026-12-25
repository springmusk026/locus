package dev.locus.core.model

/*
 * Numbers people type (docs/design/localization.md, "Right to left and digits"). An Arabic keyboard writes ٠١٢, a
 * Persian one ۰۱۲. `Char.isDigit` and `toInt` take them, but `toDouble`, a port in an address, a command and a stored
 * value don't, so what is typed becomes 0-9 where it comes in.
 */

/** This text with every decimal digit of any script as 0-9 ("٨٠٨٠" → "8080"); all else as it is. */
fun String.withAsciiDigits(): String =
    if (none { it > ASCII_END && it.isDigit() }) this
    else buildString(length) { this@withAsciiDigits.forEach { c -> append(if (c.isDigit()) '0' + Character.digit(c, DECIMAL) else c) } }

/** Only the digits of this text, as 0-9, and at most [max] of them: for a field that takes a whole number. */
fun String.asciiDigits(max: Int = Int.MAX_VALUE): String = filter(Char::isDigit).take(max).withAsciiDigits()

/** This text as a number typed by hand: digits of any script, and the Arabic decimal and thousands marks (٫ ٬). */
fun String.withAsciiNumber(): String = withAsciiDigits().replace(ARABIC_DECIMAL, '.').replace(ARABIC_THOUSANDS, "")

private const val ASCII_END = '\u007F'
private const val DECIMAL = 10
private const val ARABIC_DECIMAL = '\u066B'
private const val ARABIC_THOUSANDS = "\u066C"
