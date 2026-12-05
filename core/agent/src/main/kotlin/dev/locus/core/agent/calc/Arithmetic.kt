package dev.locus.core.agent.calc

import java.math.BigDecimal
import java.math.BigInteger

/** A worked part of an expression: its [num] and how it reads ([text]: "(12.5 × 4) ÷ 3"). */
internal data class Term(val num: Num, val text: String)

/**
 * Exact arithmetic: a recursive-descent parser over [Lexer]'s tokens that works the value out as it
 * reads (BigDecimal throughout). Precedence, lowest first: `+ -`; `* / mod`, and `of` after a
 * percentage; unary minus; `^` (right to left, so `2^3^2` is 2^9 and `-2^2` is -4); `%` after a number;
 * numbers, parentheses, `sqrt( )`, `abs( )` and `pi`. Nothing else is accepted.
 */
internal class Arithmetic private constructor(tokens: List<Token>, private val source: String) {
    private val cursor = TokenCursor(tokens)
    private var depth = 0
    val notes = mutableListOf<String>()

    private fun expression(): Term {
        var left = product()
        while (cursor.isSymbol('+') || cursor.isSymbol('-')) {
            val op = (cursor.next() as Token.Symbol).char
            left = Operations.addOrSubtract(left, product(), op, notes)
        }
        return left
    }

    private fun product(): Term {
        var left = unary()
        while (true) {
            val op = when {
                cursor.isSymbol('*') || cursor.isSymbol('/') -> (cursor.peek() as Token.Symbol).char.toString()
                cursor.isWord("of") || cursor.isWord("mod") -> (cursor.peek() as Token.Word).text
                else -> break
            }
            val opToken = cursor.next()
            if (op == "of" && !left.num.percent) fail("“of” at position ${opToken.position} works after a percentage, as in 15% of 80.")
            left = Operations.multiplyOrDivide(left, unary(), op)
        }
        missingOperator(left)
        return left
    }

    /** Two values side by side ("3 4", "2(3)", "3 x 4") are refused rather than guessed at. */
    private fun missingOperator(left: Term) {
        val t = cursor.peek()
        val startsValue = t is Token.Number || (t is Token.Symbol && t.char == '(') || (t is Token.Word && t.text !in OPERATOR_WORDS)
        if (startsValue) {
            val hint = if (t is Token.Word && t.text == "x") " Use * to multiply." else ""
            fail("Missing an operator between “${left.text}” and “${t.shown}” at position ${t.position}.$hint")
        }
    }

    private fun unary(): Term = when {
        cursor.isSymbol('-') -> { cursor.next(); val inner = unary(); Term(Num(inner.num.value.negate(), inner.num.exact, inner.num.percent), "-${inner.text}") }
        cursor.isSymbol('+') -> { cursor.next(); unary() }
        else -> power()
    }

    private fun power(): Term {
        val base = postfix()
        if (!cursor.isSymbol('^')) return base
        cursor.next()
        return Operations.power(base, unary(), notes)
    }

    private fun postfix(): Term {
        var term = primary()
        while (cursor.isSymbol('%')) {
            val sign = cursor.next()
            if (term.num.percent) fail("A second “%” at position ${sign.position}.")
            term = Term(Num(term.num.value.movePointLeft(2), term.num.exact, percent = true), "${term.text}%")
        }
        return term
    }

    private fun primary(): Term {
        val t = cursor.next()
        return when {
            t is Token.Number -> Term(Num(t.value), t.text)
            t is Token.Symbol && t.char == '(' -> group(t)
            t is Token.Word && t.text in FUNCTIONS -> function(t)
            t is Token.Word && (t.text == "pi" || t.text == "π") -> Term(Num(Operations.PI, exact = false), "π")
            t is Token.Word -> fail("Couldn't read “${t.text}” at position ${t.position} of “$source”. $UNDERSTOOD")
            t is Token.End -> fail("“$source” ends too early: a number is missing at the end.")
            else -> fail("Expected a number at position ${t.position} of “$source”, found “${t.shown}”.")
        }
    }

    private fun group(open: Token): Term {
        if (++depth > MAX_DEPTH) fail("Too many parentheses inside each other (more than $MAX_DEPTH).")
        val inner = expression()
        if (!cursor.isSymbol(')')) fail("The “(” at position ${open.position} is never closed: expected “)” at position ${cursor.peek().position}, found “${cursor.peek().shown}”.")
        cursor.next()
        depth--
        return Term(inner.num, "(${inner.text})")
    }

    private fun function(name: Token.Word): Term {
        if (!cursor.isSymbol('(')) fail("“${name.text}” at position ${name.position} needs parentheses, as in ${name.text}(2).")
        val inner = group(cursor.next())
        return Operations.function(name.text, inner)
    }

    private fun whole(): Term {
        val result = expression()
        val rest = cursor.peek()
        if (rest !is Token.End) {
            val hint = if (rest is Token.Symbol && rest.char == ')') " There is no “(” for it." else ""
            fail("Couldn't read “${source.substring(rest.position - 1)}” at position ${rest.position} of “$source”.$hint")
        }
        return result
    }

    companion object {
        /** What the error for an unknown word or character lists. */
        const val UNDERSTOOD =
            "calculate understands numbers, + - * / ^ % mod, parentheses, “of” (15% of 80), sqrt( ), abs( ) and pi; " +
                "conversions such as “3.5 km in miles”; and dates such as “2026-12-05 + 90 days” or “days between 2026-12-05 and 2027-03-01”."

        private const val MAX_DEPTH = 64
        private val FUNCTIONS = setOf("sqrt", "abs")
        private val OPERATOR_WORDS = setOf("of", "mod")

        /** [text] worked out, with any [notes] the working needed. */
        fun evaluate(text: String): Pair<Term, List<String>> {
            val parser = Arithmetic(Lexer.tokens(text), text)
            val term = parser.whole()
            return term to parser.notes
        }

        /** [text] as a plain number (no percentage), for the parts of a conversion or a percentage question. */
        fun number(text: String, role: String): Term {
            val (term, _) = evaluate(text)
            if (term.num.percent) fail("$role “$text” can't be a percentage.")
            return term
        }

        /** Whether [value] is a whole number. */
        fun isWhole(value: BigDecimal): Boolean = value.signum() == 0 || value.stripTrailingZeros().scale() <= 0

        fun toInteger(value: BigDecimal): BigInteger = value.stripTrailingZeros().toBigIntegerExact()
    }
}

/** Where [Arithmetic] is in its tokens. */
private class TokenCursor(private val tokens: List<Token>) {
    private var at = 0

    fun peek(): Token = tokens[at]

    fun next(): Token = tokens[at++]

    fun isSymbol(c: Char) = (peek() as? Token.Symbol)?.char == c

    fun isWord(w: String) = (peek() as? Token.Word)?.text == w
}
