package dev.locus.core.agent.calc

import java.math.BigDecimal

/** One piece of an arithmetic expression, at its 1-based [position] in what was written. */
internal sealed class Token(val position: Int) {
    class Number(val value: BigDecimal, val text: String, position: Int) : Token(position)

    /** `+ - * / ^ % ( )`, with `×`, `÷`, `−` and `**` already turned into these. */
    class Symbol(val char: Char, position: Int) : Token(position)

    /** A word, lower-cased: `of`, `mod`, `sqrt`, `abs`, `pi`. */
    class Word(val text: String, position: Int) : Token(position)

    class End(position: Int) : Token(position)

    /** How the token reads in an error message. */
    val shown: String get() = when (this) {
        is Number -> text
        is Symbol -> char.toString()
        is Word -> text
        is End -> "the end"
    }
}

/**
 * Splits an expression into [Token]s. Numbers are decimals with a point, optionally with commas
 * between groups of three digits (`1,234.5`) and an exponent (`1.5e3`). Anything else is refused with
 * its position: there is no `eval` and no scripting engine behind this.
 */
internal object Lexer {
    // \G: the match must start where the search does.
    private val NUMBER = Regex("""\G(?:\d{1,3}(?:,\d{3})+|\d+)?(?:\.\d+)?(?:[eE][+-]?\d+)?""")
    private val COMMA_DECIMAL = Regex("""\G\d+,\d+""")
    private const val SYMBOLS = "+-*/^%()"
    private const val MAX_EXPONENT_DIGITS = 4

    fun tokens(text: String): List<Token> {
        val out = mutableListOf<Token>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isWhitespace() -> i++
                c.isDigit() || (c == '.' && text.getOrNull(i + 1)?.isDigit() == true) -> i = number(text, i, out)
                c == '*' && text.getOrNull(i + 1) == '*' -> { out += Token.Symbol('^', i + 1); i += 2 }
                c in SYMBOLS -> { out += Token.Symbol(c, i + 1); i++ }
                c.isLetter() -> i = word(text, i, out)
                else -> fail("Couldn't read “$c” at position ${i + 1} of “$text”. ${Arithmetic.UNDERSTOOD}")
            }
        }
        out += Token.End(text.length + 1)
        return out
    }

    private fun number(text: String, start: Int, out: MutableList<Token>): Int {
        val match = NUMBER.find(text, start)?.value.orEmpty()
        if (text.getOrNull(start + match.length) == ',') {
            val written = COMMA_DECIMAL.find(text, start)?.value ?: match
            fail("“$written” at position ${start + 1}: write decimals with a point (1.5), and commas only between groups of three digits (1,234.5).")
        }
        val exponent = match.substringAfter('e', "").ifEmpty { match.substringAfter('E', "") }.trimStart('+', '-')
        if (exponent.trimStart('0').length > MAX_EXPONENT_DIGITS) fail("“$match” at position ${start + 1} is too large or too small to work with.")
        val value = runCatching { BigDecimal(match.replace(",", "")) }.getOrNull() ?: fail("Couldn't read the number “$match” at position ${start + 1}.")
        out += Token.Number(value, match, start + 1)
        return start + match.length
    }

    private fun word(text: String, start: Int, out: MutableList<Token>): Int {
        var end = start
        while (end < text.length && text[end].isLetter()) end++
        out += Token.Word(text.substring(start, end).lowercase(), start + 1)
        return end
    }
}
