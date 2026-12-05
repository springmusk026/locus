package dev.locus.core.agent.calc

import java.math.BigDecimal

/**
 * Percentages asked as questions: "12 is what % of 80", "what percent of 80 is 12", "12 as a percentage
 * of 80", "% change from 80 to 92". The parts are any arithmetic. ("15% of 80" and "80 + 15%" are plain
 * arithmetic: see [Operations].)
 */
internal object PercentQuestions {
    private const val PCT = """(?:%|percent|per cent|percentage)"""
    private val PART_OF_WHOLE = listOf(
        Regex("""^(.+?) is what $PCT of (.+)$""", RegexOption.IGNORE_CASE) to false,
        Regex("""^what $PCT is (.+?) of (.+)$""", RegexOption.IGNORE_CASE) to false,
        Regex("""^what $PCT of (.+?) is (.+)$""", RegexOption.IGNORE_CASE) to true,
        Regex("""^(.+?) as (?:a )?$PCT of (.+)$""", RegexOption.IGNORE_CASE) to false,
    )
    private val CHANGE = Regex("""^(?:$PCT )?(?:change|increase|decrease|difference) from (.+?) to (.+)$""", RegexOption.IGNORE_CASE)
    private val HUNDRED = BigDecimal(100)

    fun evaluate(text: String): Calculation? = CHANGE.find(text)?.let { m -> change(m.groupValues[1], m.groupValues[2]) } ?: partOfWhole(text)

    private fun partOfWhole(text: String): Calculation? {
        val (match, swapped) = PART_OF_WHOLE.firstNotNullOfOrNull { (regex, swapped) -> regex.find(text)?.let { it to swapped } } ?: return null
        val (part, whole) = if (swapped) match.groupValues[2] to match.groupValues[1] else match.groupValues[1] to match.groupValues[2]
        val p = Arithmetic.number(part.trim(), "The part")
        val w = Arithmetic.number(whole.trim(), "The whole")
        val result = Operations.percentOf(p.num, w.num)
        val shown = Numbers.show(result.value, result.exact)
        return Calculation("$shown%", "${p.text} ÷ ${w.text} × 100 = $shown%.", rounded(shown))
    }

    private fun change(fromText: String, toText: String): Calculation {
        val from = Arithmetic.number(fromText.trim(), "The starting value")
        val to = Arithmetic.number(toText.trim(), "The new value")
        if (from.num.value.signum() == 0) fail("A change from 0 has no percentage: division by zero.")
        val difference = to.num.value.subtract(from.num.value)
        val result = Operations.divide(Num(difference.multiply(HUNDRED), from.num.exact && to.num.exact), Num(from.num.value.abs()))
        val shown = Numbers.show(result.value, result.exact)
        val sign = if (result.value.signum() > 0) "+" else ""
        val word = if (result.value.signum() < 0) "a decrease" else "an increase"
        return Calculation(
            "$sign$shown% ($word)",
            "(${to.text} - ${from.text}) ÷ ${Numbers.show(from.num.value.abs(), true).text} × 100 = $sign$shown%.",
            rounded(shown),
        )
    }

    private fun rounded(shown: Numbers.Shown) = listOfNotNull("Rounded to ${Numbers.SHOWN_DIGITS} significant digits.".takeIf { shown.approximate })
}
