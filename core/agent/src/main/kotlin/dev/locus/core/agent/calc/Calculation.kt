package dev.locus.core.agent.calc

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** What calculate couldn't read or work out. The message goes to the model as it is, so it says exactly what and where. */
class CalcException(message: String) : Exception(message)

/** Stops the calculation with [message] (docs/design/everyday-tools.md, "Errors"). */
internal fun fail(message: String): Nothing = throw CalcException(message)

/**
 * calculate's answer: the [result] as a person would read it, how it was worked out ([how], one line),
 * and anything assumed on the way ([notes]: a US gallon, a month's last day, a rounded value).
 */
data class Calculation(val result: String, val how: String, val notes: List<String> = emptyList()) {
    /** The tool's whole reply. */
    val text: String get() = buildString {
        append(result)
        append("\nHow: ").append(how)
        notes.distinct().forEach { append("\nNote: ").append(it) }
    }
}

/**
 * A number on its way through a calculation: its [value], whether it is still [exact] (a division
 * that doesn't end, a square root and pi are not), and whether it was written as a [percent] (`15%` is
 * held as 0.15), which changes what `+` and `-` mean (`80 + 15%` is 92).
 */
internal data class Num(val value: BigDecimal, val exact: Boolean = true, val percent: Boolean = false)

/** The precision, magnitude and display rules every part of the calculator shares. */
internal object Numbers {
    /** Digits kept while working: far more than any answer shows, so rounding never shows in a result. */
    private const val WORKING_DIGITS = 50
    val WORKING: MathContext = MathContext(WORKING_DIGITS, RoundingMode.HALF_EVEN)

    /** Significant digits shown for a value that isn't exact. */
    const val SHOWN_DIGITS = 15

    /** Exact values longer than this many digits are shown rounded, like inexact ones. */
    private const val LONGEST_EXACT = 40

    /** Results are kept between 10^-MAX_MAGNITUDE and 10^MAX_MAGNITUDE. */
    const val MAX_MAGNITUDE = 1000

    /** Plain notation from 10^-PLAIN_BELOW to 10^PLAIN_ABOVE; scientific outside it. */
    private const val PLAIN_ABOVE = 21
    private const val PLAIN_BELOW = 7

    /** [value]'s power of ten: 3 for 1234.5, -2 for 0.012. */
    fun magnitude(value: BigDecimal): Int = value.precision() - value.scale() - 1

    /** [num], unless it has grown past [MAX_MAGNITUDE] digits either way; rounded to [WORKING] when it has more digits. */
    fun checked(num: Num, what: String): Num {
        val v = num.value
        if (v.signum() == 0) return num.copy(value = BigDecimal.ZERO)
        val mag = magnitude(v)
        when {
            mag > MAX_MAGNITUDE -> fail("The result of $what is too large: over 10^$MAX_MAGNITUDE.")
            mag < -MAX_MAGNITUDE -> fail("The result of $what is too small: under 10^-$MAX_MAGNITUDE.")
        }
        return if (v.precision() > WORKING_DIGITS) num.copy(value = v.round(WORKING), exact = false) else num
    }

    /** [value] as a person reads it, and whether that is rounded: "12.36", "0.333333333333333", "1.07150860718627 × 10^301". */
    fun show(value: BigDecimal, exact: Boolean): Shown {
        val rounded = !exact || value.precision() > LONGEST_EXACT
        val v = (if (rounded) value.round(MathContext(SHOWN_DIGITS, RoundingMode.HALF_EVEN)) else value).stripTrailingZeros()
        val mag = magnitude(v)
        val text = when {
            v.signum() == 0 -> "0"
            mag in -PLAIN_BELOW..PLAIN_ABOVE -> v.toPlainString()
            else -> scientific(v, mag)
        }
        // A rounded value that happens to be exact as shown (1/4 kept to 50 digits) isn't marked.
        return Shown(text, rounded && v.compareTo(value) != 0)
    }

    private fun scientific(v: BigDecimal, mag: Int): String {
        val digits = v.unscaledValue().abs().toString()
        val mantissa = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
        return (if (v.signum() < 0) "-" else "") + mantissa + " × 10^" + mag
    }

    /** A shown value: its [text], and whether it is [approximate] (then results put "≈" before it). */
    data class Shown(val text: String, val approximate: Boolean) {
        override fun toString(): String = if (approximate) "≈ $text" else text
    }
}
