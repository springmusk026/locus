package dev.locus.core.data.tasks

import dev.locus.core.testing.SeededRule
import dev.locus.core.testing.shorterLists
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.random.Random

/**
 * Schedules in random time zones, half of them near a clock change, while runs start late, the task is edited, the phone's
 * clock jumps and the phone travels (#854 has the examples). The next run is always ahead, on a day the period allows, at its
 * time of day, and no day's run goes out twice.
 */
class TaskTimingSeededTest {
    private enum class What { RUN, EDIT, CLOCK, TRAVEL }

    /** One thing that happens: [amount] is how late a run starts, how far ahead of it the edit is or how far the clock jumps, in minutes. */
    private data class Event(val what: What, val amount: Long, val zone: ZoneId)

    /** A task saved at [start] in [zone] for [minute] every [days] days, and what happens to it. */
    private data class Plan(val zone: ZoneId, val start: Instant, val minute: Int, val days: Int, val events: List<Event>)

    private fun rule(cases: Int, kinds: List<What>) = SeededRule(
        cases = cases,
        shorter = { plan: Plan -> shorterLists(plan.events).map { plan.copy(events = it) } },
    ) { r ->
        val zone = ZONES.random(r)
        Plan(zone, r.instant(zone), r.minute(), listOf(1, 1, 2, 7, 7, 14).random(r), List(r.nextInt(1, 12)) { r.event(kinds) })
    }

    private fun Random.event(kinds: List<What>) = when (val what = kinds.random(this)) {
        // Mostly a few minutes late, sometimes held back for weeks.
        What.RUN -> Event(what, if (nextInt(4) == 0) nextLong(60 * 24 * 30) else nextLong(30), UTC)
        What.EDIT -> Event(what, nextLong(1, 60 * 24 * 3), UTC)
        What.CLOCK -> Event(what, nextLong(-60 * 24 * 10, 60 * 24 * 10), UTC)
        What.TRAVEL -> Event(what, 0, ZONES.random(this))
    }

    /** Half the times on the hour, the half hour or at midnight, where clocks change. */
    private fun Random.minute() = if (nextBoolean()) nextInt(TaskTiming.DAY_MINUTES.toInt()) else listOf(0, 0, 30, 60, 90, 120, 150, 180, 1_410).random(this)

    /** A moment from 2025 to 2040, every other time within three days of a clock change in [zone]. */
    private fun Random.instant(zone: ZoneId): Instant {
        val any = Instant.ofEpochSecond(nextLong(FROM, TO))
        val change = if (nextBoolean()) zone.rules.nextTransition(any)?.instant else null
        return change?.plusSeconds(nextLong(-3 * DAY, 3 * DAY)) ?: any
    }

    /** [minute] on [day] as the zone's own rules give it: moved past a skipped hour, the first of a repeated one. */
    private fun expected(day: LocalDate, minute: Int, zone: ZoneId): Instant {
        val local = day.atTime(LocalTime.of(minute / 60, minute % 60))
        val change = zone.rules.getTransition(local)
        return if (change == null) local.toInstant(zone.rules.getOffset(local)) else local.toInstant(change.offsetBefore)
    }

    /** What the phone does with one task: the run that waits and the day it is for. */
    private class Phone(plan: Plan, var day: LocalDate, var due: Instant) {
        var zone = plan.zone
        var now: Instant = plan.start
        val sent = mutableListOf<LocalDate>()
    }

    /** What is wrong with [next] as the run after now, for [day]. */
    private fun Phone.wrong(plan: Plan, next: Instant, allowed: (LocalDate) -> Boolean): String? {
        val day = plannedDay(plan.minute, next, zone)
        val state = "at $now in $zone the next run is $next, for $day (${day.dayOfWeek}); before: $due, for ${this.day}; sent: $sent"
        return when {
            !next.isAfter(now) -> "not ahead: $state"
            !allowed(day) -> "on the wrong day: $state"
            // After a move east past its time, the planned run stays as it was.
            next != due && next != expected(day, plan.minute, zone) -> "not at its time of day: $state"
            day in sent -> "a day twice: $state"
            else -> null
        }
    }

    /** What is wrong once [event] has happened, or null. */
    private fun Phone.happens(plan: Plan, event: Event): String? {
        val next = when (event.what) {
            What.CLOCK -> null.also { now = now.plus(event.amount, ChronoUnit.MINUTES) }
            What.TRAVEL -> null.also { zone = event.zone }
            What.RUN -> {
                now = maxOf(now, due).plus(event.amount, ChronoUnit.MINUTES)
                sent += day
                TaskTiming.next(plan.minute, plan.days, due, now, zone)
            }
            What.EDIT -> {
                // Some time before the run, or after it while it hasn't started.
                now = maxOf(now, due.minus(event.amount, ChronoUnit.MINUTES))
                TaskTiming.resume(plan.minute, due, now, zone, plan.days)
            }
        }
        return next?.let { scheduled(plan, it, edited = event.what == What.EDIT) }
    }

    /** Takes [next] as the run that waits, after a run or an edit; what is wrong with it, or null. */
    private fun Phone.scheduled(plan: Plan, next: Instant, edited: Boolean): String? {
        val from = day
        val stays = edited && due.isAfter(now)
        return wrong(plan, next) { if (stays) it == from else it.isAfter(from) && ChronoUnit.DAYS.between(from, it) % plan.days == 0L }.also {
            // The run whose time came is on its way: an edit then doesn't send it again.
            if (edited && !stays) sent += from
            day = plannedDay(plan.minute, next, zone)
            due = next
        }
    }

    private fun problem(plan: Plan): String? {
        val first = TaskTiming.first(plan.minute, plan.start, plan.zone)
        val today = plan.start.atZone(plan.zone).toLocalDate()
        val soonest = listOf(today, today.plusDays(1)).map { expected(it, plan.minute, plan.zone) }.first { it.isAfter(plan.start) }
        if (first != soonest) return "the first run is $first, not $soonest"
        val phone = Phone(plan, if (soonest == expected(today, plan.minute, plan.zone)) today else today.plusDays(1), first)
        return plan.events.firstNotNullOfOrNull { phone.happens(plan, it) }
    }

    @Test
    fun `the next run is ahead, on its day and never twice, across clock changes and jumps`() =
        rule(20_000, listOf(What.RUN, What.RUN, What.EDIT, What.CLOCK)).holds(::problem)

    @Test
    fun `the same while the phone travels`() = rule(20_000, listOf(What.RUN, What.RUN, What.EDIT, What.TRAVEL)).holds(::problem)

    @Test
    fun `the task sheet lists the days a task will run on`() = rule(5_000, listOf(What.RUN)).holds { plan ->
        val runs = upcomingRuns(plan.minute, plan.days * TaskTiming.DAY_MINUTES, plan.start, plan.zone, RUNS)
        val first = plannedDay(plan.minute, runs[0], plan.zone)
        val wanted = List(RUNS) { expected(first.plusDays(it * plan.days.toLong()), plan.minute, plan.zone) }
        if (runs == wanted && runs[0].isAfter(plan.start)) null else "it lists $runs, not $wanted"
    }

    @Test
    fun `quiet hours end at the next such time on the clock`() = rule(20_000, listOf(What.RUN)).holds { plan ->
        val end = TaskTiming.nextOnClock(plan.minute, plan.start, plan.zone)
        val clock = end.atZone(plan.zone)
        // Moved past a skipped hour, also from 23:30 to 00:30 of the next day.
        val skipped = listOf(0L, 1L).any { expected(clock.toLocalDate().minusDays(it), plan.minute, plan.zone) == end }
        when {
            !end.isAfter(plan.start) -> "it is over already: $end"
            // A day, and the most a clock change adds.
            Duration.between(plan.start, end) > Duration.ofHours(26) -> "it is too far away: $end"
            clock.hour * 60 + clock.minute != plan.minute && !skipped -> "it is at another time: $clock"
            else -> null
        }
    }

    private companion object {
        const val DAY = 86_400L
        const val RUNS = 6
        val UTC: ZoneId = ZoneOffset.UTC
        val FROM = Instant.parse("2025-01-01T00:00:00Z").epochSecond
        val TO = Instant.parse("2040-01-01T00:00:00Z").epochSecond

        /**
         * The world's zones by name, in one order everywhere. Without those a planned day can't be told for: only the moment is
         * stored, and -11:00 and +14:00 read as a day off from elsewhere ([plannedDay] says so).
         */
        val ZONES: List<ZoneId> = ZoneId.getAvailableZoneIds().sorted().filter { '/' in it && !it.startsWith("Etc/") && !it.startsWith("SystemV/") }
            .map(ZoneId::of).filter { zone ->
                val offsets = (0..15L).flatMap { y -> listOf(0L, 182L).map { zone.rules.getOffset(Instant.ofEpochSecond(FROM + (y * 365 + it) * DAY)).totalSeconds } }
                offsets.all { it in -10 * 3_600 until 14 * 3_600 }
            }
    }
}
