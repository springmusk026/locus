package dev.locus.core.agent.calc

/**
 * "3.5 km in miles", "72 °F to C", "(2 + 3) GiB as MB": an amount (any arithmetic), its unit, a joining
 * word and the unit wanted. Nothing here guesses: an amount without a unit, an unknown unit or two
 * kinds of unit is an error that says which.
 */
internal object Conversions {
    private val JOINERS = setOf("in", "to", "into", "as", "->", "→")

    /** [text] converted, or null when it isn't written as a conversion at all. */
    fun evaluate(text: String): Calculation? {
        val words = text.split(' ').filter { it.isNotEmpty() }
        // Each joining word from the right: "5 in in cm" splits at the second "in".
        val splits = words.indices.reversed().filter { words[it].lowercase() in JOINERS && it in 1 until words.lastIndex }
        val found = splits.firstNotNullOfOrNull { i ->
            val target = words.subList(i + 1, words.size).joinToString(" ")
            val from = words.subList(0, i).joinToString(" ")
            Units.named(target)?.let { to -> Units.trailing(from)?.let { (amount, unit) -> Triple(amount, unit, to) } }
        }
        if (found == null) {
            explainNearMiss(words, splits)
            return null
        }
        val (amount, from, to) = found
        if (amount.isEmpty()) fail("“${from.symbol}” needs an amount before it, as in 3.5 ${from.symbol} in ${to.symbol}.")
        val value = Arithmetic.number(amount, "The amount")
        val converted = Units.convert(value.num.value, from, to)
        val exact = converted.exact && value.num.exact
        val shown = Numbers.show(converted.value, exact)
        val input = Numbers.show(value.num.value, value.num.exact).text
        val how = if (from === to) {
            "the same unit"
        } else {
            listOf(from, to).filter { it.symbol != it.dimension.base || it.dimension == Dimension.TEMPERATURE }
                .joinToString("; ") { it.definition } + ", so $input ${from.symbol} = $shown ${to.symbol}"
        }
        val notes = listOfNotNull(from.note, to.note) + listOfNotNull("Rounded to ${Numbers.SHOWN_DIGITS} significant digits.".takeIf { shown.approximate })
        return Calculation("$shown ${to.symbol}", "$input ${from.symbol} in ${to.symbol}: $how.", notes)
    }

    /**
     * Written like a conversion but not one: say what's wrong (an unknown unit, no unit on the amount)
     * rather than letting arithmetic call the unit an unknown word.
     */
    private fun explainNearMiss(words: List<String>, splits: List<Int>) {
        val i = splits.firstOrNull() ?: return
        val target = words.subList(i + 1, words.size).joinToString(" ")
        val from = words.subList(0, i).joinToString(" ")
        val toUnit = Units.named(target)
        val fromUnit = Units.trailing(from)
        when {
            toUnit == null && fromUnit != null -> fail("“$target” isn't a unit calculate knows. Units: ${Units.KNOWN}.")
            toUnit != null && fromUnit == null && from.any { it.isLetter() } ->
                fail("“$from” doesn't end in a unit calculate knows. Units: ${Units.KNOWN}.")
            toUnit != null && fromUnit == null -> fail("“$from” has no unit: write one, as in $from ${toUnit.dimension.base} in ${toUnit.symbol}.")
        }
    }
}
