package dev.locus.core.model

import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** What a repeating reminder counts in (docs/design/phone-integrations.md, "Repeating reminders"). */
@Serializable
enum class RepeatUnit {
    /** Real hours: "every 2 hours" is two hours on the clock face or not, across a clock change too. */
    HOURS,

    /** Calendar days at the same wall-clock time. */
    DAYS,

    /** Weeks, on [ReminderRepeat.days] (or the first reminder's weekday), at the same wall-clock time. */
    WEEKS,

    /** Months on the first reminder's day of the month; a shorter month uses its last day. */
    MONTHS,
}

/**
 * How a reminder repeats. Every time is worked out from [start] (the first reminder's wall-clock date
 * and time), never from the previous one, so a monthly reminder on the 31st is back on the 31st after
 * February, and a daily 9:00 stays 9:00 across clock changes and time zones. Hours are real hours,
 * counted from [startAt].
 *
 * Kept in the settings store inside [Reminder]; fields may be added with defaults, never renamed.
 */
@Serializable
data class ReminderRepeat(
    val unit: RepeatUnit,
    /** Every this many [unit]s (1 = every one). */
    val every: Int = 1,
    /** [RepeatUnit.WEEKS]: ISO days of the week, 1 (Monday) to 7 (Sunday). Empty: [start]'s weekday. */
    val days: List<Int> = emptyList(),
    /** Stops after this many reminders in all, counted from [start]; null: never. */
    val count: Int? = null,
    /** The last date one may be due (ISO local date, inclusive); null: never. */
    val until: String? = null,
    /** The first reminder's wall-clock date and time (ISO, `2026-11-10T09:00`). Filled in when set. */
    val start: String = "",
    /** The first reminder's instant (epoch ms); what [RepeatUnit.HOURS] counts from. */
    val startAt: Long = 0,
    /** How many reminders of the series came before the one due now, shown or skipped. */
    val done: Int = 0,
) {
    /** The weekdays it falls on, sorted; for weeks with none given, [start]'s. */
    fun weekdays(): List<Int> = days.filter { it in WEEK_DAYS }.distinct().sorted().ifEmpty { listOf(startLocal().dayOfWeek.value) }

    fun startLocal(): LocalDateTime = LocalDateTime.parse(start)

    fun untilDate(): LocalDate? = until?.let(LocalDate::parse)

    /** Weekdays Monday to Friday, every week. */
    val isWeekdays: Boolean get() = unit == RepeatUnit.WEEKS && every == 1 && weekdays() == WEEKDAYS

    /** How many reminders are left after the one due now; null when it doesn't stop after a number. */
    val left: Int? get() = count?.let { (it - done - 1).coerceAtLeast(0) }

    companion object {
        /** ISO day numbers, Monday (1) to Sunday (7). */
        val WEEK_DAYS = 1..7
        val WEEKDAYS = listOf(1, 2, 3, 4, 5)
        const val MAX_COUNT = 1000
        private const val MAX_HOURS = 24
        private const val MAX_DAYS = 365
        private const val MAX_WEEKS = 52
        private const val MAX_MONTHS = 24

        /** The largest [every] for each [unit]: a day, a year, a year, two years. */
        fun maxEvery(unit: RepeatUnit): Int = when (unit) {
            RepeatUnit.HOURS -> MAX_HOURS
            RepeatUnit.DAYS -> MAX_DAYS
            RepeatUnit.WEEKS -> MAX_WEEKS
            RepeatUnit.MONTHS -> MAX_MONTHS
        }
    }
}

/** One reminder of a series: when it is due ([at], epoch ms) and its wall-clock time ([local], null for hours). */
data class Occurrence(val at: Long, val local: LocalDateTime?)

/**
 * The arithmetic of repeating reminders (docs/design/phone-integrations.md, "Repeating reminders"): the first
 * time a rule allows, the one after a given one, and where a series ends. Pure java.time, so it is the same on
 * the phone and in tests. Wall-clock times become instants in the zone given: a time that a clock change skips
 * (02:30 on a spring-forward night) moves forward by the gap, and one that happens twice takes the earlier.
 */
object Recurrence {
    /** Why a rule can't be used, in English for the model; null when it can. */
    fun problem(repeat: ReminderRepeat): String? = when {
        repeat.every !in 1..ReminderRepeat.maxEvery(repeat.unit) ->
            "every must be 1–${ReminderRepeat.maxEvery(repeat.unit)} for ${repeat.unit.name.lowercase()}."
        repeat.days.any { it !in ReminderRepeat.WEEK_DAYS } -> "Days of the week must be Monday to Sunday."
        repeat.days.isNotEmpty() && repeat.unit != RepeatUnit.WEEKS -> "Days of the week only go with a weekly repeat."
        repeat.count != null && repeat.count !in 1..ReminderRepeat.MAX_COUNT -> "times must be 1–${ReminderRepeat.MAX_COUNT}."
        repeat.until != null && runCatching { LocalDate.parse(repeat.until) }.isFailure -> "until must be a date like 2026-12-31."
        else -> null
    }

    /**
     * The first time on or after [local] that [repeat] allows: [local] itself, except for weeks on days that
     * don't include its weekday ("weekdays" asked for on a Saturday starts on Monday).
     */
    fun firstOnOrAfter(repeat: ReminderRepeat, local: LocalDateTime): LocalDateTime {
        val days = if (repeat.unit == RepeatUnit.WEEKS && repeat.days.isNotEmpty()) repeat.weekdays() else return local
        return generateSequence(local) { it.plusDays(1) }.first { it.dayOfWeek.value in days }
    }

    /**
     * The reminder after the one due now (number [ReminderRepeat.done] + 1, at [currentLocal] / [currentAt]),
     * in [zone]; null when the series ends with the current one.
     */
    fun next(repeat: ReminderRepeat, currentLocal: LocalDateTime?, currentAt: Long, zone: ZoneId): Occurrence? {
        val ended = repeat.count != null && repeat.done + 2 > repeat.count
        val next = if (ended) null else when (repeat.unit) {
            RepeatUnit.HOURS -> Occurrence(repeat.startAt + (repeat.done + 1).toLong() * repeat.every * HOUR_MS, null)
            RepeatUnit.DAYS -> wallClock(repeat.startLocal().plusDays((repeat.done + 1).toLong() * repeat.every), zone)
            RepeatUnit.MONTHS -> wallClock(repeat.startLocal().plusMonths((repeat.done + 1).toLong() * repeat.every), zone)
            RepeatUnit.WEEKS -> wallClock(nextWeekly(repeat, currentLocal ?: Instant.ofEpochMilli(currentAt).atZone(zone).toLocalDateTime()), zone)
        }
        // Past the last date: the series has ended.
        return next?.takeUnless { n ->
            val day = n.local?.toLocalDate() ?: Instant.ofEpochMilli(n.at).atZone(zone).toLocalDate()
            repeat.untilDate()?.let { day.isAfter(it) } == true
        }
    }

    /**
     * [rule] beginning at the first time it allows from [local] ([at] for hours): [ReminderRepeat.start] and
     * [ReminderRepeat.startAt] set, nothing done yet. Null when its last date is before that first time.
     */
    fun begin(rule: ReminderRepeat, local: LocalDateTime, at: Long, zone: ZoneId): ReminderRepeat? {
        val first = if (rule.unit == RepeatUnit.HOURS) Occurrence(at, null) else wallClock(firstOnOrAfter(rule, local), zone)
        val day = first.local?.toLocalDate() ?: Instant.ofEpochMilli(first.at).atZone(zone).toLocalDate()
        return rule.copy(start = (first.local ?: local).toString(), startAt = first.at, done = 0)
            .takeUnless { s -> s.untilDate()?.let { day.isAfter(it) } == true }
    }

    /** The first [n] times (epoch ms) of [series] from its start, fewer when it ends sooner. */
    fun times(series: ReminderRepeat, n: Int, zone: ZoneId): List<Long> {
        val out = mutableListOf<Long>()
        var rule = series
        var current: Occurrence? = Occurrence(series.startAt, if (series.unit == RepeatUnit.HOURS) null else series.startLocal())
        while (current != null && out.size < n) {
            out += current.at
            current = next(rule, current.local, current.at, zone)
            rule = rule.copy(done = rule.done + 1)
        }
        return out
    }

    /** [local] as an instant in [zone]: a skipped time moves on by the gap, a doubled one takes the earlier. */
    fun wallClock(local: LocalDateTime, zone: ZoneId): Occurrence = Occurrence(local.atZone(zone).toInstant().toEpochMilli(), local)

    /** The first weekly time strictly after [after], in the weeks the rule counts (every [ReminderRepeat.every]th from [ReminderRepeat.start]'s week). */
    private fun nextWeekly(repeat: ReminderRepeat, after: LocalDateTime): LocalDateTime {
        val start = repeat.startLocal()
        val days = repeat.weekdays()
        val firstWeek = start.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val afterWeek = after.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val weeks = ChronoUnit.WEEKS.between(firstWeek, afterWeek).coerceAtLeast(0)
        var week = weeks - weeks % repeat.every
        repeat(WEEKS_LOOKED_AT) {
            for (day in days) {
                val candidate = firstWeek.plusWeeks(week).plusDays(day - 1L).atTime(start.toLocalTime())
                if (candidate.isAfter(after) && !candidate.isBefore(start)) return candidate
            }
            week += repeat.every
        }
        error("No weekly time after $after")
    }

    private const val HOUR_MS = 60 * 60 * 1000L

    /** The week [nextWeekly]'s time is in, the next counted one, and one more for safety. */
    private const val WEEKS_LOOKED_AT = 3
}
