package dev.locus.core.agent.calc

import java.math.BigDecimal
import java.math.MathContext

/** What each operator and function does to [Term]s (docs/design/everyday-tools.md, "Arithmetic"). */
internal object Operations {
    /** Exponents are whole numbers up to this size, either sign. */
    const val MAX_EXPONENT = 1000

    /** π to the working precision; anything using it is marked approximate. */
    val PI = BigDecimal("3.14159265358979323846264338327950288419716939937510582097494459")

    private const val HUNDRED = 100

    /**
     * `a + b` and `a - b`. A percentage added to a number is that much of it: `80 + 15%` is 80 + 12 = 92,
     * as on a calculator and in everyday speech; two percentages add as percentages.
     */
    fun addOrSubtract(left: Term, right: Term, op: Char, notes: MutableList<String>): Term {
        val l = left.num
        val r = right.num
        val text = "${left.text} $op ${right.text}"
        val value = if (r.percent && !l.percent) {
            notes += "${left.text} $op ${right.text} ${if (op == '+') "adds" else "takes away"} ${right.text} of ${left.text}."
            val change = l.value.multiply(r.value)
            if (op == '+') l.value.add(change) else l.value.subtract(change)
        } else {
            if (op == '+') l.value.add(r.value) else l.value.subtract(r.value)
        }
        return Term(Numbers.checked(Num(value, l.exact && r.exact, l.percent && r.percent), "“$text”"), text)
    }

    /** `a * b`, `a / b`, `a mod b`, and `p% of b`. */
    fun multiplyOrDivide(left: Term, right: Term, op: String): Term {
        val l = left.num
        val r = right.num
        val text = "${left.text} ${SHOWN_OPERATORS[op] ?: op} ${right.text}"
        if ((op == "/" || op == "mod") && r.value.signum() == 0) fail("Division by zero in “$text”.")
        val num = when (op) {
            "/" -> divide(l, r)
            "mod" -> Num(l.value.remainder(r.value), l.exact && r.exact)
            else -> Num(l.value.multiply(r.value), l.exact && r.exact)
        }
        return Term(Numbers.checked(num, "“$text”"), text)
    }

    fun divide(l: Num, r: Num): Num = try {
        Num(l.value.divide(r.value), l.exact && r.exact)
    } catch (_: ArithmeticException) {
        // A division that never ends (1/3): kept to the working precision and marked.
        Num(l.value.divide(r.value, Numbers.WORKING), exact = false)
    }

    /** `a ^ n` for a whole number n, at most [MAX_EXPONENT] either way. */
    fun power(base: Term, exponent: Term, notes: MutableList<String>): Term {
        val text = "${base.text}^${exponent.text}"
        val e = exponent.num.value
        if (exponent.num.percent || !Arithmetic.isWhole(e)) fail("Only whole-number exponents work: “$text”.")
        val n = Arithmetic.toInteger(e)
        if (n.abs() > BigDecimal(MAX_EXPONENT).toBigInteger()) fail("Exponents are limited to $MAX_EXPONENT either way: “$text”.")
        val b = base.num.value
        val power = n.toInt()
        if (b.signum() == 0 && power < 0) fail("Division by zero in “$text”: zero to a negative power.")
        if (b.signum() == 0 && power == 0) notes += "0^0 is taken as 1."
        // Checked before working it out, so 10^1000 * 10^1000 never builds a two-thousand-digit number.
        if (b.signum() != 0 && Numbers.magnitude(b).toLong() * power > Numbers.MAX_MAGNITUDE) {
            fail("The result of “$text” is too large: over 10^${Numbers.MAX_MAGNITUDE}.")
        }
        val raised = raise(b, kotlin.math.abs(power))
        val num = if (power >= 0) raised else divide(Num(BigDecimal.ONE), raised)
        return Term(Numbers.checked(num.copy(exact = num.exact && base.num.exact), "“$text”"), text)
    }

    /** [b] to the power [n] (0 or more): exactly while that stays a few thousand digits, else to the working precision. */
    private fun raise(b: BigDecimal, n: Int): Num =
        if (b.precision().toLong() * n <= EXACT_POWER_DIGITS) Num(b.pow(n)) else Num(b.pow(n, Numbers.WORKING), exact = false)

    /** How many digits an exact power may have before it is worked out rounded instead. */
    private const val EXACT_POWER_DIGITS = 4000L

    /** `sqrt(x)` and `abs(x)`. */
    fun function(name: String, inner: Term): Term {
        val text = "$name${inner.text}"
        val v = inner.num.value
        val num = when (name) {
            "abs" -> inner.num.copy(value = v.abs())
            else -> {
                if (v.signum() < 0) fail("“$text”: a negative number has no real square root.")
                squareRoot(v).let { root -> Num(root, inner.num.exact && root.multiply(root).compareTo(v) == 0) }
            }
        }
        return Term(Numbers.checked(num, "“$text”"), text)
    }

    /** √[v] by Newton's method at the working precision (BigDecimal.sqrt needs Android 13). */
    private fun squareRoot(v: BigDecimal): BigDecimal {
        if (v.signum() == 0) return BigDecimal.ZERO
        val two = BigDecimal(2)
        val d = v.toDouble()
        // A double's root to start from, or a power of ten for numbers past a double's range.
        var x = if (d.isFinite() && d > 0.0) BigDecimal(Math.sqrt(d)) else BigDecimal.ONE.scaleByPowerOfTen(Numbers.magnitude(v) / 2)
        repeat(NEWTON_STEPS) { x = x.add(v.divide(x, Numbers.WORKING)).divide(two, Numbers.WORKING) }
        // An exact root (√2.25) comes back exactly, not as 1.4999…
        val tidy = x.round(MathContext(Numbers.SHOWN_DIGITS + 2)).stripTrailingZeros()
        return if (tidy.multiply(tidy).compareTo(v) == 0) tidy else x
    }

    /** Enough for 50 digits from a double's 16 (each step doubles them), with room for numbers past a double's range. */
    private const val NEWTON_STEPS = 12

    /** A percentage [part] of [whole]: 12 of 80 → 15. */
    fun percentOf(part: Num, whole: Num): Num {
        if (whole.value.signum() == 0) fail("Division by zero: a percentage of 0.")
        return divide(Num(part.value.multiply(BigDecimal(HUNDRED)), part.exact), whole)
    }

    private val SHOWN_OPERATORS = mapOf("*" to "×", "/" to "÷")
}
