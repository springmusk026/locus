package dev.locus.core.agent.calc

import java.time.DateTimeException
import java.time.LocalDate
import java.time.Period
import java.time.YearMonth
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.time.temporal.IsoFields
import java.util.Locale

/**
 * Date maths on the ISO calendar (java.time): days between two dates, a date moved by days, weeks,
 * months or years, and the weekday of a date. Dates are written YYYY-MM-DD, or today, tomorrow and
 * yesterday in the phone's time zone ([today]).
 */
internal class DateMath(private val today: LocalDate) {
    /** [text] worked out, or null when it has no date in it at all. */
    fun evaluate(text: String): Calculation? {
        if (!ANY_DATE.containsMatchIn(text)) return null
        val t = text.lowercase()
        return forms.firstNotNullOfOrNull { (regex, work) -> regex.find(t)?.let(work) } ?: fail(
            "Couldn't read “$text” as date maths. Write dates as YYYY-MM-DD (or today, tomorrow, yesterday), as in " +
                "“days between 2026-12-05 and 2027-03-01”, “2026-12-05 + 90 days”, “30 days before 2027-01-01” or “weekday of 2027-01-01”.",
        )
    }

    /** Each form of date maths and what it does with its match, tried in order. */
    private val forms: List<Pair<Regex, (MatchResult) -> Calculation>> = listOf(
        BETWEEN to { m -> between(m.groupValues[1], date(m.groupValues[2]), date(m.groupValues[3])) },
        MINUS to { m -> between("", date(m.groupValues[2]), date(m.groupValues[1])) },
        SHIFT to { m -> shift(date(m.groupValues[1]), m.groupValues[2]) },
        RELATIVE to { m -> shift(date(m.groupValues[4]), (if (m.groupValues[3] == "before") "-" else "+") + " ${m.groupValues[1]} ${m.groupValues[2]}") },
        WEEKDAY to { m -> weekday(date(m.groupValues[1])) },
    )

    private fun date(token: String): LocalDate = when (token) {
        "today" -> today
        "tomorrow" -> today.plusDays(1)
        "yesterday" -> today.minusDays(1)
        else -> written(token)
    }

    private fun written(token: String): LocalDate {
        val (y, m, d) = token.split('-').map { it.toInt() }
        if (y < 1) fail("“$token”: years start at 0001.")
        if (m !in 1..MONTHS) fail("“$token”: there is no month $m (months go from 01 to 12).")
        val month = YearMonth.of(y, m)
        if (d !in 1..month.lengthOfMonth()) {
            fail("“$token”: ${month.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} $y has ${month.lengthOfMonth()} days.")
        }
        return LocalDate.of(y, m, d)
    }

    private fun between(unit: String, from: LocalDate, to: LocalDate): Calculation {
        val days = ChronoUnit.DAYS.between(from, to)
        val (start, end) = if (days >= 0) from to to else to to from
        val span = days.let { if (it < 0) -it else it }
        val period = Period.between(start, end)
        val weeks = "${plural(span / WEEK, "week")} and ${plural(span % WEEK, "day")}"
        val calendar = listOfNotNull(
            plural(period.years.toLong(), "year").takeIf { period.years > 0 },
            plural(period.months.toLong(), "month").takeIf { period.months > 0 || period.years > 0 },
            plural(period.days.toLong(), "day"),
        ).joinToString(", ")
        val sign = if (days < 0) "-" else ""
        val result = when (unit) {
            "weeks" -> "$sign$weeks"
            "months", "years" -> "$sign$calendar"
            else -> "$sign${plural(span, "day")}"
        }
        val order = if (days < 0) " (${show(from)} is after ${show(to)}, so the answer is negative)" else ""
        return Calculation(
            result,
            "from ${show(start)} to ${show(end)}: ${plural(span, "day")}, which is $weeks, or $calendar$order.",
            listOf("The first day is counted and the last isn't; add 1 to count both."),
        )
    }

    private fun shift(start: LocalDate, terms: String): Calculation {
        var date = start
        val notes = mutableListOf<String>()
        val steps = TERM.findAll(terms).map { m ->
            val amount = m.groupValues[2].toLongOrNull()?.takeIf { it <= MAX_AMOUNT } ?: fail("“${m.groupValues[2]}” is too many to add to a date.")
            val unit = UNIT_WORDS[m.groupValues[3]] ?: fail("“${m.groupValues[3]}”: a date moves by days, weeks, months or years.")
            val signed = if (m.groupValues[1] == "-") -amount else amount
            val before = date
            date = try {
                before.plus(signed, unit).takeIf { it.year in 1..LAST_YEAR }
            } catch (_: DateTimeException) {
                null
            } ?: fail("${show(before)} ${m.groupValues[1]} ${plural(amount, unit.name.lowercase().removeSuffix("s"))} falls outside years 1 to $LAST_YEAR.")
            if ((unit == ChronoUnit.MONTHS || unit == ChronoUnit.YEARS) && date.dayOfMonth != before.dayOfMonth) {
                notes += "${date.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} ${date.year} has no day ${before.dayOfMonth}, so it is the month's last day."
            }
            "${m.groupValues[1]} ${plural(amount, unit.name.lowercase().removeSuffix("s"))}"
        }.toList()
        if (steps.isEmpty()) fail("Nothing to add to ${show(start)}.")
        if (steps.size > 1) notes += "Applied from left to right."
        return Calculation(show(date), "${show(start)} ${steps.joinToString(" ")} = ${show(date)}.", notes)
    }

    private fun weekday(date: LocalDate): Calculation = Calculation(
        dayName(date),
        "$date is a ${dayName(date)}: day ${date.dayOfYear} of ${date.year}, ISO week ${date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)}" +
            (if (date.isLeapYear) " (a leap year)" else "") + ".",
    )

    private fun dayName(date: LocalDate) = date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)

    /** "2026-12-05 (Saturday)" */
    private fun show(date: LocalDate) = "$date (${dayName(date)})"

    private fun plural(n: Long, word: String) = if (n == 1L) "1 $word" else "$n ${word}s"

    companion object {
        private const val MONTHS = 12
        private const val LAST_YEAR = 9999
        private const val WEEK = 7L

        /** Bigger amounts can't stay inside years 1 to 9999 anyway (3.65 million days). */
        private const val MAX_AMOUNT = 10_000_000L

        private const val DATE = """(\d{4}-\d{1,2}-\d{1,2}|today|tomorrow|yesterday)"""
        private val ANY_DATE = Regex("""(?:^|[^\d-])\d{4}-\d{1,2}-\d{1,2}(?:$|[^\d-])|\b(?:today|tomorrow|yesterday)\b""", RegexOption.IGNORE_CASE)
        private val BETWEEN = Regex("""^(?:(?:how many )?(days|weeks|months|years) )?(?:between|from) $DATE (?:and|to|until|till) $DATE$""")
        private val MINUS = Regex("""^$DATE ?- ?$DATE$""")
        private val SHIFT = Regex("""^$DATE((?: ?[+-] ?\d+ ?[a-z]+)+)$""")
        private val TERM = Regex("""([+-]) ?(\d+) ?([a-z]+)""")
        private val RELATIVE = Regex("""^(\d+) ?([a-z]+) (after|before|from) $DATE$""")
        private val WEEKDAY = Regex("""^(?:(?:what )?(?:day of (?:the )?week|weekday|day) (?:is |was |of |on |for )?)?$DATE\??$""")

        private val UNIT_WORDS: Map<String, ChronoUnit> = buildMap {
            listOf("d", "day", "days").forEach { put(it, ChronoUnit.DAYS) }
            listOf("w", "wk", "wks", "week", "weeks").forEach { put(it, ChronoUnit.WEEKS) }
            listOf("mo", "month", "months").forEach { put(it, ChronoUnit.MONTHS) }
            listOf("y", "yr", "yrs", "year", "years").forEach { put(it, ChronoUnit.YEARS) }
        }
    }
}
