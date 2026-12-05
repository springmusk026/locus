package dev.locus.core.agent.calc

import java.math.BigDecimal

/** What a unit measures, with the unit every other one of its kind is defined against. */
internal enum class Dimension(val word: String, val base: String) {
    LENGTH("length", "m"),
    MASS("mass", "kg"),
    VOLUME("volume", "L"),
    AREA("area", "m²"),
    SPEED("speed", "m/s"),
    DATA("data size", "bit"),
    TIME("time", "s"),
    TEMPERATURE("temperature", "K"),
}

/**
 * One unit: in base units, a value x of it is (x + [offset]) × [num] ÷ [den]. Only temperatures have an
 * offset (an affine conversion); a ratio keeps exact factors exact (1 km/h is 1000/3600 m/s, which no
 * decimal holds). [note] is said whenever the unit is used: which gallon, how long a month is.
 */
internal class UnitDef(
    val symbol: String,
    val name: String,
    val dimension: Dimension,
    val num: BigDecimal,
    val den: BigDecimal = BigDecimal.ONE,
    val offset: BigDecimal = BigDecimal.ZERO,
    val note: String? = null,
) {
    /** "1 mi = 1609.344 m", or how a temperature turns into kelvin. */
    val definition: String get() = when {
        dimension == Dimension.TEMPERATURE && symbol == dimension.base -> "K is the base"
        dimension == Dimension.TEMPERATURE -> "K = ($symbol + ${offset.toPlainString()}) × ${ratio()}".replace(" × 1", "")
        else -> "1 $symbol = ${ratio()} ${dimension.base}"
    }

    private fun ratio(): String = if (den.compareTo(BigDecimal.ONE) == 0) num.toPlainString() else "${num.toPlainString()}/${den.toPlainString()}"
}

/** A way of writing a unit; [caseSensitive] ones (MB, Mb) are matched before the rest. */
internal class Alias(val text: String, val unit: UnitDef, val caseSensitive: Boolean)

/**
 * The fixed unit table: length, mass, volume, temperature, area, speed, data sizes (decimal and
 * binary) and time. Exact definitions throughout (an inch is 0.0254 m, a pound 0.45359237 kg, a US
 * gallon 3.785411784 L), so a conversion is only rounded where the answer doesn't end.
 */
internal object Units {
    private val table = UnitBuilder().also(UnitTable::fill)
    private val defs: List<UnitDef> get() = table.defs

    /** Words that name more than one unit: refused with the choices. */
    private val AMBIGUOUS = mapOf(
        "ton" to "“ton” could be a tonne (1000 kg), a short ton (US, 907.18474 kg) or a long ton (UK, 1016.0469088 kg): write which.",
        "tons" to "“tons” could be tonnes (1000 kg), short tons (US, 907.18474 kg) or long tons (UK, 1016.0469088 kg): write which.",
    )

    /** Every alias, longest first and case-sensitive before the rest, so "fl oz" beats "oz" and "Mb" beats "mb". */
    private val ordered: List<Alias> by lazy { table.aliases.sortedWith(compareByDescending<Alias> { it.text.length }.thenByDescending { it.caseSensitive }) }

    /** The unit [text] names on its own ("miles", "°F", "km/h"); null when it isn't one. */
    fun named(text: String): UnitDef? {
        val t = squash(text)
        AMBIGUOUS[t.lowercase()]?.let { fail(it) }
        return ordered.firstOrNull { matches(it, t, 0) && it.text.length == t.length }?.unit
    }

    /**
     * [text] split into what comes before its unit and the unit ("3.5 km" → "3.5" and km), when it ends
     * in one right after a number, a space or a closing parenthesis.
     */
    fun trailing(text: String): Pair<String, UnitDef>? {
        val t = squash(text)
        AMBIGUOUS.keys.firstOrNull { t.lowercase().endsWith(" $it") }?.let { fail(AMBIGUOUS.getValue(it)) }
        return ordered.firstNotNullOfOrNull { alias ->
            val start = t.length - alias.text.length
            val before = t.getOrNull(start - 1)
            val boundary = before == null || before.isDigit() || before == ' ' || before == ')' || before == '.'
            if (start >= 0 && boundary && matches(alias, t, start)) t.substring(0, start).trim() to alias.unit else null
        }
    }

    private fun matches(alias: Alias, text: String, start: Int): Boolean =
        start >= 0 && text.regionMatches(start, alias.text, 0, alias.text.length, ignoreCase = !alias.caseSensitive)

    /** Spaces collapsed, and "°" kept with its letter ("° F" → "°F"). */
    private fun squash(text: String) = text.trim().replace(Regex("\\s+"), " ").replace("° ", "°")

    /** The units of [dimension], for an error that lists them. */
    fun examples(dimension: Dimension): String = defs.filter { it.dimension == dimension }.map { it.symbol }.distinct().joinToString(", ")

    /** Every kind of unit with its symbols, for an error about a unit that isn't known. */
    val KNOWN: String by lazy { Dimension.entries.joinToString("; ") { "${it.word}: ${examples(it)}" } }

    /** [value] of [from] in [to]: exact where the answer ends, else to the working precision. */
    fun convert(value: BigDecimal, from: UnitDef, to: UnitDef): Num {
        if (from.dimension != to.dimension) {
            val hint = if (from.symbol == "oz" && to.dimension == Dimension.VOLUME) " For fluid ounces write fl oz." else ""
            fail("Can't convert ${from.name} (${from.dimension.word}) to ${to.name} (${to.dimension.word}).$hint")
        }
        // base = (value + from.offset) × from.num ÷ from.den; result = base × to.den ÷ to.num − to.offset.
        val top = value.add(from.offset).multiply(from.num).multiply(to.den)
        val bottom = from.den.multiply(to.num)
        val ratio = Operations.divide(Num(top), Num(bottom))
        return Numbers.checked(ratio.copy(value = ratio.value.subtract(to.offset)), "the conversion")
    }
}

/** Collects the unit table ([UnitTable]) before [Units] uses it. */
internal class UnitBuilder {
    val defs = mutableListOf<UnitDef>()
    val aliases = mutableListOf<Alias>()

    /**
     * A unit of [dimension] written [symbol] and called [name], worth [factor] ÷ [den] base units (after
     * adding [offset]). [aliases] match in any case; [exact] ones only as written (MB is a megabyte, Mb a
     * megabit), and with [symbolExact] the symbol itself is one of those.
     */
    @Suppress("LongParameterList")
    fun add(
        dimension: Dimension,
        symbol: String,
        name: String,
        factor: String,
        vararg aliases: String,
        den: String = "1",
        offset: String = "0",
        note: String? = null,
        exact: List<String> = emptyList(),
        symbolExact: Boolean = false,
    ) {
        val def = UnitDef(symbol, name, dimension, BigDecimal(factor), BigDecimal(den), BigDecimal(offset), note)
        defs += def
        val loose = (listOfNotNull(symbol.takeUnless { symbolExact }, name) + aliases).map { it.lowercase() }.distinct()
        loose.forEach { this.aliases += Alias(it, def, caseSensitive = false) }
        (exact + listOfNotNull(symbol.takeIf { symbolExact })).distinct().forEach { this.aliases += Alias(it, def, caseSensitive = true) }
    }
}
