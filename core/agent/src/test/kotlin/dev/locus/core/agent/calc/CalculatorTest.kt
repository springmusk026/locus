package dev.locus.core.agent.calc

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** calculate's engine (docs/design/everyday-tools.md): arithmetic, percentages, units and dates, and its errors. */
class CalculatorTest {
    private val today: LocalDate = LocalDate.of(2026, 12, 5)

    private fun calc(input: String) = Calculator.calculate(input, today)
    private fun result(input: String) = calc(input).result
    private fun error(input: String): String = assertFailsWith<CalcException>(input) { calc(input) }.message!!

    // Arithmetic.

    @Test
    fun `precedence and associativity`() {
        assertEquals("7", result("1 + 2 * 3"))
        assertEquals("9", result("(1 + 2) * 3"))
        assertEquals("3", result("10 - 4 - 3"))
        assertEquals("2", result("100 / 10 / 5"))
        assertEquals("512", result("2^3^2"))
        assertEquals("-4", result("-2^2"))
        assertEquals("4", result("(-2)^2"))
        assertEquals("0.125", result("2^-3"))
        assertEquals("8", result("2**3"))
        assertEquals("1", result("10 mod 3"))
        assertEquals("-1", result("--1 - 2"))
        assertEquals("6", result("2 × 3"))
        assertEquals("2", result("6 ÷ 3"))
    }

    @Test
    fun `decimals are exact, and a division that doesn't end is rounded and said so`() {
        assertEquals("0.3", result("0.1 + 0.2"))
        assertEquals("3.305", result("1.10 + 2.205"))
        assertEquals("2469", result("1,234.5 * 2"))
        assertEquals("1001", result("1e3 + 1"))
        assertEquals("0.5", result(".5"))
        val third = calc("(12.5*4)/3")
        assertEquals("≈ 16.6666666666667", third.result)
        assertEquals("(12.5 × 4) ÷ 3 = ≈ 16.6666666666667.", third.how)
        assertTrue(third.notes.any { "doesn't end" in it }, third.notes.toString())
        assertEquals("0.25", result("1/4"))
        assertEquals("1.5", result("sqrt(2.25)"))
        assertEquals("≈ 1.4142135623731", result("sqrt(2)"))
        assertEquals("3", result("abs(-3)"))
        assertEquals("≈ 3.14159265358979", result("pi"))
    }

    @Test
    fun `percentages in their everyday forms`() {
        assertEquals("12.36", result("15% of 82.40"))
        assertEquals("94.76", result("82.40 + 15%"))
        assertEquals("70.04", result("82.40 - 15%"))
        assertTrue(calc("82.40 + 15%").notes.single().contains("adds 15% of 82.40"))
        assertEquals("30", result("200 * 15%"))
        assertEquals("400", result("100 / 25%"))
        assertEquals("50% (0.5)", result("50%"))
        assertEquals("15%", result("12 is what % of 80"))
        assertEquals("15%", result("what percent of 80 is 12"))
        assertEquals("15%", result("what percentage is 12 of 80"))
        assertEquals("25%", result("20 as a percentage of 80"))
        assertEquals("+15% (an increase)", result("% change from 80 to 92"))
        assertEquals("-25% (a decrease)", result("change from 100 to 75"))
        assertEquals("12.36", result("What is 15% of 82.40?"))
    }

    @Test
    fun `division by zero says where`() {
        assertTrue("Division by zero in “1 ÷ 0”" in error("1/0"), error("1/0"))
        assertTrue("Division by zero" in error("5 mod 0"))
        assertTrue("Division by zero" in error("0^-1"))
        assertTrue("Division by zero" in error("12 is what % of 0"))
        assertTrue("change from 0" in error("% change from 0 to 5"))
        assertTrue("Division by zero" in error("1 / (2 - 2)"))
    }

    @Test
    fun `huge and tiny numbers stay bounded`() {
        assertEquals("18446744073709551616", result("2^64"))
        assertEquals("1.267650600228229401496703205376 × 10^30", result("2^100"))
        assertEquals("≈ 1.07150860718627 × 10^301", result("2^1000"))
        assertEquals("9.999999999999999999800000000000000000001 × 10^39", result("99999999999999999999 * 99999999999999999999"))
        assertTrue("too large" in error("10^999 * 100"), error("10^999 * 100"))
        assertTrue("too large" in error("10^1000 * 10^1000"))
        assertTrue("too small" in error("10^-999 / 100"))
        assertTrue("limited to 1000" in error("2^10000"))
        assertTrue("whole-number exponents" in error("2^0.5"))
        assertTrue("too large or too small" in error("1e99999"))
        assertEquals("1", result("0^0"))
        assertTrue(calc("0^0").notes.any { "0^0" in it })
    }

    @Test
    fun `invalid input says what wasn't understood and where`() {
        assertTrue("Missing an operator between “3” and “4” at position 3" in error("3 4"), error("3 4"))
        assertTrue("Use * to multiply" in error("3 x 4"))
        assertTrue("Missing an operator" in error("2(3)"))
        assertTrue("ends too early" in error("2 +"))
        assertTrue("The “(” at position 1 is never closed" in error("(1+2"), error("(1+2"))
        assertTrue("There is no “(” for it" in error("1+2)"))
        assertTrue("Couldn't read “foo” at position 1" in error("foo"))
        assertTrue("Couldn't read “#” at position 3" in error("1 # 2"))
        assertTrue("write decimals with a point" in error("1,5 + 1"))
        assertTrue("A second “%”" in error("5%%"))
        assertTrue("“of” at position 3 works after a percentage" in error("2 of 3"))
        assertTrue("negative number has no real square root" in error("sqrt(-1)"))
        assertTrue("needs parentheses" in error("sqrt 4"))
        assertTrue("Nothing to calculate" in error("  "))
        assertTrue("takes up to 500" in error("1+".repeat(250) + "1"))
        assertTrue("Too many parentheses" in error("(".repeat(70) + "1" + ")".repeat(70)))
        assertEquals("1", result("(".repeat(60) + "1" + ")".repeat(60)))
    }

    // Units.

    @Test
    fun `length, mass and volume`() {
        assertEquals("≈ 2.17479917283067 mi", result("3.5 km in miles"))
        assertEquals("1.609344 km", result("1 mi in km"))
        assertEquals("12.7 cm", result("5 in in cm"))
        assertEquals("5000 m", result("(2+3) km in m"))
        assertEquals("3.048 m", result("10 ft to m"))
        assertEquals("1852 m", result("1 nmi in m"))
        assertEquals("0.45359237 kg", result("1 lb in kg"))
        assertEquals("≈ 2.20462262184878 lb", result("1 kg in pounds"))
        assertEquals("6.35029318 kg", result("1 stone in kg"))
        assertEquals("1000 kg", result("1 tonne in kg"))
        val gallon = calc("1 gallon in L")
        assertEquals("3.785411784 L", gallon.result)
        assertTrue(gallon.notes.any { "US gallon" in it })
        assertEquals("4.54609 L", result("1 imperial gallon in litres"))
        assertEquals("236.5882365 mL", result("1 cup in ml"))
        assertEquals("29.5735295625 mL", result("1 fl oz in mL"))
        assertEquals("1000 L", result("1 m3 in L"))
    }

    @Test
    fun `temperature is affine`() {
        assertEquals("212 °F", result("100 °C in °F"))
        assertEquals("-40 °C", result("-40 F in C"))
        assertEquals("-273.15 °C", result("0 K in C"))
        assertEquals("37 °C", result("98.6 °F to C"))
        assertEquals("273.15 K", result("0 celsius in kelvin"))
        assertEquals("32 °F", result("0°C to fahrenheit"))
        assertTrue("K = (°F + 459.67) × 5/9" in calc("100 F in C").how, calc("100 F in C").how)
    }

    @Test
    fun `area, speed, data and time`() {
        assertEquals("4046.8564224 m²", result("1 acre in m2"))
        assertEquals("≈ 2.47105381467165 ac", result("1 ha in acres"))
        assertEquals("0.09290304 m²", result("1 sq ft in m²"))
        assertEquals("96.56064 km/h", result("60 mph in km/h"))
        assertEquals("36 km/h", result("10 m/s in km/h"))
        assertEquals("1.852 km/h", result("1 knot in kph"))
        assertEquals("1073.741824 MB", result("1 GiB in MB"))
        assertEquals("0.931322574615478515625 GiB", result("1 GB in GiB"))
        assertEquals("12.5 MB", result("100 Mb in MB"))
        assertEquals("1000 B", result("1 KB in B"))
        assertEquals("1024 KiB", result("1 MiB in KiB"))
        val lower = calc("5 mb in kB")
        assertEquals("5000 kB", lower.result)
        assertTrue(lower.notes.any { "read as bytes" in it })
        assertEquals("1.5 h", result("90 min in h"))
        assertEquals("86400 s", result("1 day in seconds"))
        val year = calc("1 year in days")
        assertEquals("365.2425 d", year.result)
        assertTrue(year.notes.any { "365.2425" in it })
        assertEquals("1500 ms", result("1.5 s in ms"))
    }

    @Test
    fun `units that don't fit say why`() {
        assertTrue("could be a tonne" in error("1 ton in kg"), error("1 ton in kg"))
        assertTrue("Can't convert kilograms (mass) to metres (length)" in error("5 kg in m"), error("5 kg in m"))
        assertTrue("write fl oz" in error("1 oz in ml"))
        assertTrue("“furlongs” isn't a unit calculate knows" in error("3 km in furlongs"), error("3 km in furlongs"))
        assertTrue("doesn't end in a unit" in error("3 parsecs in km"), error("3 parsecs in km"))
        assertTrue("“5” has no unit" in error("5 to mm"), error("5 to mm"))
        assertTrue("needs an amount" in error("km in m"), error("km in m"))
    }

    @Test
    fun `short symbols that look alike name the right unit`() {
        val names = listOf("m", "mm", "mi", "min", "nm", "NM", "c", "f", "K", "t", "l", "L", "Kb", "KB", "kB", "Mb", "MB")
            .associateWith { Units.named(it)?.name }
        assertEquals(
            mapOf(
                "m" to "metres", "mm" to "millimetres", "mi" to "miles", "min" to "minutes", "nm" to "nanometres", "NM" to "nautical miles",
                "c" to "degrees Celsius", "f" to "degrees Fahrenheit", "K" to "kelvin", "t" to "tonnes", "l" to "litres", "L" to "litres",
                "Kb" to "kilobits", "KB" to "kilobytes", "kB" to "kilobytes", "Mb" to "megabits", "MB" to "megabytes",
            ),
            names,
        )
    }

    // Dates.

    @Test
    fun `days between two dates`() {
        val span = calc("days between 2026-12-05 and 2027-03-01")
        assertEquals("86 days", span.result)
        assertTrue("2026-12-05 (Saturday)" in span.how && "2027-03-01 (Monday)" in span.how, span.how)
        assertTrue(span.notes.any { "add 1 to count both" in it })
        assertEquals("12 weeks and 2 days", result("weeks between 2026-12-05 and 2027-03-01"))
        assertEquals("2 months, 24 days", result("months between 2026-12-05 and 2027-03-01"))
        assertEquals("86 days", result("2027-03-01 - 2026-12-05"))
        assertEquals("-86 days", result("from 2027-03-01 to 2026-12-05"))
        assertEquals("1 day", result("between today and tomorrow"))
        assertEquals("1 year, 0 months, 0 days", result("years between 2026-12-05 and 2027-12-05"))
    }

    @Test
    fun `leap years`() {
        assertEquals("366 days", result("days between 2028-01-01 and 2029-01-01"))
        assertEquals("365 days", result("days between 2027-01-01 and 2028-01-01"))
        assertEquals("2028-02-29 (Tuesday)", result("2028-02-28 + 1 day"))
        assertEquals("2027-03-01 (Monday)", result("2027-02-28 + 1 day"))
        assertTrue("February 2027 has 28 days" in error("2027-02-29 + 1 day"), error("2027-02-29 + 1 day"))
        assertTrue("February 2100 has 28 days" in error("weekday of 2100-02-29"))
        assertEquals("Tuesday", result("weekday of 2000-02-29"))
    }

    @Test
    fun `month ends clamp, and say so`() {
        val jan = calc("2027-01-31 + 1 month")
        assertEquals("2027-02-28 (Sunday)", jan.result)
        assertTrue(jan.notes.any { "February 2027 has no day 31" in it }, jan.notes.toString())
        assertEquals("2028-02-29 (Tuesday)", result("2028-01-31 + 1 month"))
        assertEquals("2029-02-28 (Wednesday)", result("2028-02-29 + 1 year"))
        assertEquals("2027-04-30 (Friday)", result("2027-03-31 + 1 month"))
        assertEquals("2026-11-30 (Monday)", result("2026-12-31 - 1 month"))
    }

    @Test
    fun `moving a date`() {
        val ninety = calc("2026-12-05 + 90 days")
        assertEquals("2027-03-05 (Friday)", ninety.result)
        assertEquals("2026-12-05 (Saturday) + 90 days = 2027-03-05 (Friday).", ninety.how)
        assertEquals("2026-12-19 (Saturday)", result("today + 2 weeks"))
        assertEquals("2026-12-02 (Wednesday)", result("30 days before 2027-01-01"))
        assertEquals("2027-01-04 (Monday)", result("30 days from today"))
        assertEquals("2027-01-07 (Thursday)", result("2026-12-05 + 1 month + 2 days"))
        assertEquals("2026-11-28 (Saturday)", result("2026-12-05 - 1 week"))
        assertEquals("Friday", result("weekday of 2027-01-01"))
        assertEquals("Saturday", result("what day is today"))
        assertEquals("Saturday", result("2026-12-05"))
    }

    @Test
    fun `dates that can't be read say why`() {
        assertTrue("there is no month 13" in error("2026-13-01 + 1 day"), error("2026-13-01 + 1 day"))
        assertTrue("November 2026 has 30 days" in error("days between 2026-11-31 and 2026-12-05"))
        assertTrue("a date moves by days, weeks, months or years" in error("2026-12-05 + 3 fortnights"))
        assertTrue("outside years 1 to 9999" in error("9999-12-31 + 1 day"), error("9999-12-31 + 1 day"))
        assertTrue("outside years 1 to 9999" in error("2026-12-05 + 9000000 days"))
        assertTrue("too many" in error("2026-12-05 + 99999999 days"))
        assertTrue("as date maths" in error("2026-12-05 times 2"))
    }

    @Test
    fun `the reply carries the result, how and notes`() {
        assertEquals("12.36\nHow: 15% of 82.40 = 12.36.", calc("15% of 82.40").text)
        assertTrue(calc("1 gallon in L").text.contains("\nNote: A gallon is the US gallon"))
    }
}
