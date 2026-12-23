package dev.locus.core.data.tasks

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * When a task that runs "every day at 07:00" runs next, by the wall clock of the user's zone. A fixed
 * 1,440-minute period drifts an hour when the clocks change; the next run is instead worked out from
 * the local date and time, and enqueued once the last one has run (see [WorkManagerTaskWork]).
 *
 * A time that doesn't exist on a day (02:30 when the clocks jump from 02:00 to 03:00) runs at the same
 * distance after the jump (03:30); one that happens twice (01:30 when they go back) runs the first time.
 * The day after, it is at its own time again.
 */
internal object TaskTiming {
    const val DAY_MINUTES = 1_440L
    private const val MINUTES_PER_HOUR = 60

    /** The first run: the next [minuteOfDay] (minutes after local midnight) after [now]. */
    fun first(minuteOfDay: Int, now: Instant, zone: ZoneId): Instant {
        var day = now.atZone(zone).toLocalDate()
        while (true) {
            val at = at(day, minuteOfDay, zone)
            if (at.toInstant().isAfter(now)) return at.toInstant()
            day = day.plusDays(1)
        }
    }

    /**
     * The run after the one that was due at [due]: [everyDays] local days after the day it was planned for
     * ([plannedDay], so a run planned in another zone keeps its weekday here) at [minuteOfDay], and never at or
     * before [now], so a run that Android held for hours doesn't make the next one late too.
     */
    fun next(minuteOfDay: Int, everyDays: Int, due: Instant, now: Instant, zone: ZoneId): Instant =
        after(plannedDay(minuteOfDay, due, zone), minuteOfDay, everyDays, now, zone)

    /**
     * The run to enqueue when a schedule is set up again (a changed condition, an edit, a restart): the day the
     * [planned] run was for, at [minuteOfDay] here, so a weekly task keeps its weekday, also after a move to
     * another zone. When that time has passed here but [planned] itself is still ahead (a move east), [planned]
     * stays, so an edit never skips a run. When [planned] has passed (the run is going, or the task comes back weeks
     * later), the next day [everyDays] apart from it. With nothing planned, the next [minuteOfDay].
     */
    fun resume(minuteOfDay: Int, planned: Instant?, now: Instant, zone: ZoneId, everyDays: Int = 1): Instant {
        if (planned == null) return first(minuteOfDay, now, zone)
        val day = plannedDay(minuteOfDay, planned, zone)
        val here = at(day, minuteOfDay, zone).toInstant()
        return when {
            // Its time came, so that run went or is going: never the same day's again, also just after a move west.
            !planned.isAfter(now) -> after(day, minuteOfDay, everyDays, now, zone)
            here.isAfter(now) -> here
            else -> planned
        }
    }

    /** The first of [day] + [everyDays], + 2 × [everyDays] ... at [minuteOfDay] that is after [now]. */
    private fun after(day: LocalDate, minuteOfDay: Int, everyDays: Int, now: Instant, zone: ZoneId): Instant {
        val step = everyDays.coerceAtLeast(1).toLong()
        var next = day.plusDays(step)
        while (true) {
            val at = at(next, minuteOfDay, zone)
            if (at.toInstant().isAfter(now)) return at.toInstant()
            next = next.plusDays(step)
        }
    }

    /**
     * The one run to enqueue for a task scheduled every [intervalMinutes], as its time of day and when it is
     * due; null for a plain period (one that isn't whole days, or a task with no time of day). [requested] is
     * a time of day asked for now (a new task's, or one the user just picked in the editor): it replaces
     * [stored] and starts from its next occurrence. Without one, a stored time keeps the day of its [planned] run,
     * then every [intervalMinutes] in local days from it ([resume]).
     */
    fun dailyRun(intervalMinutes: Long, requested: Int?, stored: Int?, planned: Instant?, now: Instant, zone: ZoneId): Pair<Int, Instant>? {
        return when {
            intervalMinutes % DAY_MINUTES != 0L -> null
            requested != null -> requested to first(requested, now, zone)
            else -> stored?.let { it to resume(it, planned, now, zone, (intervalMinutes / DAY_MINUTES).toInt()) }
        }
    }

    /**
     * Whether a run that was due at [due] at [minuteOfDay] is still the task's schedule, by what is on record
     * now ([slotMinute], [slotPlanned]): false once the task was scheduled again meanwhile (another time picked,
     * back to a plain period, a restore), so the run doesn't enqueue a next one over the new schedule.
     */
    fun stillScheduled(minuteOfDay: Int, due: Long, slotMinute: Int?, slotPlanned: Long?): Boolean =
        slotMinute == minuteOfDay && slotPlanned == due

    /** [minuteOfDay] on [day] in [zone], a skipped time after the jump and a repeated one the first time (see above). */
    internal fun at(day: LocalDate, minuteOfDay: Int, zone: ZoneId): ZonedDateTime =
        ZonedDateTime.of(day, LocalTime.of(minuteOfDay / 60, minuteOfDay % 60), zone)

    /**
     * The next [minuteOfDay] by the wall clock after [now]: today's while that minute is still ahead of the time on
     * the clock now, else tomorrow's. The day comes first, so a time skipped today (02:30, when the clocks jump to
     * 03:00) can't turn tomorrow's into 03:30 too. A time that happens twice is the first one, or the second when
     * the clocks have gone back and it is ahead on the clock again. For a time that isn't a whole-day schedule's own: quiet hours ending, and the
     * first run of a task every few hours that starts at a time of day.
     */
    fun nextOnClock(minuteOfDay: Int, now: Instant, zone: ZoneId): Instant {
        val clock = now.atZone(zone)
        val today = minuteOfDay > clock.hour * MINUTES_PER_HOUR + clock.minute
        val at = at(if (today) clock.toLocalDate() else clock.toLocalDate().plusDays(1), minuteOfDay, zone)
        return sequenceOf(at, at.withLaterOffsetAtOverlap()).map { it.toInstant() }.firstOrNull { it.isAfter(now) }
            ?: first(minuteOfDay, now, zone)
    }

    /**
     * Whether an extra trigger check due at [newDue] should replace the one already waiting for [pendingDue]
     * (null: none; at or before [now]: it has run or is running). A later one never cancels a nearer one: the
     * nearer check works out when to look again.
     */
    fun replacesCheck(pendingDue: Long?, newDue: Long, now: Long): Boolean =
        pendingDue == null || pendingDue <= now || newDue <= pendingDue
}
