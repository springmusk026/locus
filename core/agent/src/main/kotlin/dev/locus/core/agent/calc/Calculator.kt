package dev.locus.core.agent.calc

import java.time.LocalDate

/**
 * calculate's engine (docs/design/everyday-tools.md): one string in, an exact answer and how it was
 * worked out back, or a [CalcException] saying what wasn't understood. Pure Kotlin: BigDecimal for
 * numbers, a fixed unit table, java.time for dates. No eval, no scripting engine, no network.
 */
object Calculator {
    /** Longer input is refused before anything is read. */
    const val MAX_INPUT = 500

    private val LEADING_WORDS = Regex("""^(?:what is|what's|whats|calculate|compute|convert|how much is)\s+""", RegexOption.IGNORE_CASE)

    /** Works out [input]; [today] is the date "today" means. Throws [CalcException] with the reason when it can't. */
    fun calculate(input: String, today: LocalDate = LocalDate.now()): Calculation {
        if (input.length > MAX_INPUT) fail("The expression is ${input.length} characters; calculate takes up to $MAX_INPUT.")
        val text = normalize(input)
        if (text.isEmpty()) fail("Nothing to calculate: give an expression such as “(12.5*4)/3”, “15% of 82.40”, “3.5 km in miles” or “2026-12-05 + 90 days”.")
        return DateMath(today).evaluate(text)
            ?: PercentQuestions.evaluate(text)
            ?: Conversions.evaluate(text)
            ?: arithmetic(text)
    }

    private fun arithmetic(text: String): Calculation {
        val (term, notes) = Arithmetic.evaluate(text)
        val shown = Numbers.show(term.num.value, term.num.exact)
        val rounded = "Rounded to ${Numbers.SHOWN_DIGITS} significant digits; the exact value doesn't end.".takeIf { shown.approximate && term.num.exact.not() }
            ?: "Rounded to ${Numbers.SHOWN_DIGITS} significant digits.".takeIf { shown.approximate }
        // A bare percentage reads both ways: "15% (0.15)".
        val result = if (term.num.percent) "${Numbers.show(term.num.value.movePointRight(2), term.num.exact)}% (${shown.text})" else shown.toString()
        return Calculation(result, "${term.text} = $result.", notes + listOfNotNull(rounded))
    }

    /** One space between words, the usual symbols for times, divide and minus, and no question around it. */
    private fun normalize(input: String): String = input
        .replace('×', '*').replace('·', '*').replace('÷', '/').replace('−', '-').replace('–', '-')
        .replace(' ', ' ').replace(Regex("\\s+"), " ")
        .trim().trimEnd('=', '?', ' ').trim()
        .replace(LEADING_WORDS, "")
}
