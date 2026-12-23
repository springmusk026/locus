package dev.locus.core.data.tasks

import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals

/** The runs the task sheet lists are the ones the scheduler enqueues (#854). */
class UpcomingRunsTest {
    private val newYork = ZoneId.of("America/New_York")
    private val lisbon = ZoneId.of("Europe/Lisbon")
    private val kathmandu = ZoneId.of("Asia/Kathmandu")
    private val auckland = ZoneId.of("Pacific/Auckland")

    private fun at(zone: ZoneId, y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, zone).toInstant()

    private fun local(runs: List<Instant>, zone: ZoneId) = runs.map { it.atZone(zone).toLocalDateTime().toString() }

    /** What WorkManagerTaskWork enqueues for a new task, then what TaskWorker enqueues as each run ends a few minutes in. */
    private fun scheduled(minute: Int, interval: Long, now: Instant, zone: ZoneId, count: Int): List<Instant> {
        val days = (interval / TaskTiming.DAY_MINUTES).toInt()
        val first = TaskTiming.dailyRun(interval, minute, null, null, now, zone)!!.second
        return generateSequence(first) { due -> TaskTiming.next(minute, days, due, due.plusSeconds(4 * 60), zone) }.take(count).toList()
    }

    @Test
    fun `whole-day periods list the scheduler's runs, entry by entry, across both clock changes`() {
        val zones = listOf(newYork, lisbon, kathmandu, auckland)
        // Days before each zone's changes (none in Kathmandu), and an ordinary week.
        val starts = listOf(
            ZonedDateTime.of(2026, 3, 5, 9, 15, 0, 0, newYork), ZonedDateTime.of(2026, 10, 29, 9, 15, 0, 0, newYork),
            ZonedDateTime.of(2026, 3, 26, 9, 15, 0, 0, lisbon), ZonedDateTime.of(2026, 10, 22, 9, 15, 0, 0, lisbon),
            ZonedDateTime.of(2026, 4, 2, 9, 15, 0, 0, auckland), ZonedDateTime.of(2026, 9, 24, 9, 15, 0, 0, auckland),
            ZonedDateTime.of(2026, 6, 10, 9, 15, 0, 0, kathmandu),
        ).map { it.toInstant() }
        val times = listOf(7 * 60, 30, 2 * 60 + 30, 1 * 60 + 30, 23 * 60 + 45)
        for (zone in zones) for (now in starts) for (minute in times) for (interval in listOf(1_440L, 2_880L, 10_080L)) {
            assertEquals(scheduled(minute, interval, now, zone, 6), upcomingRuns(minute, interval, now, zone, 6), "$zone $now $minute $interval")
        }
    }

    @Test
    fun `daily at 7 stays at 7 across the changes`() {
        assertEquals(
            listOf("2026-03-07T07:00", "2026-03-08T07:00", "2026-03-09T07:00"),
            local(upcomingRuns(7 * 60, 1_440, at(newYork, 2026, 3, 6, 9), newYork, 3), newYork),
        )
        assertEquals(
            listOf("2026-10-31T07:00", "2026-11-01T07:00", "2026-11-02T07:00"),
            local(upcomingRuns(7 * 60, 1_440, at(newYork, 2026, 10, 30, 9), newYork, 3), newYork),
        )
    }

    @Test
    fun `other periods are elapsed time from the next time on the clock, or from now`() {
        val now = at(newYork, 2026, 3, 8, 3, 40)
        // 02:30 doesn't exist today and has passed: tomorrow's 02:30, then every hour.
        assertEquals(
            listOf("2026-03-09T02:30", "2026-03-09T03:30", "2026-03-09T04:30"),
            local(upcomingRuns(2 * 60 + 30, 60, now, newYork, 3), newYork),
        )
        assertEquals(listOf(now, now.plusSeconds(6 * 3_600), now.plusSeconds(12 * 3_600)), upcomingRuns(null, 360, now, newYork, 3))
        // Right after saving, on whole days too.
        assertEquals(listOf(now, now.plusSeconds(86_400)), upcomingRuns(null, 1_440, now, newYork, 2))
    }

    @Test
    fun `the next time on the clock picks the day first, through both changes`() {
        val half = 2 * 60 + 30
        // Before the jump: today's 02:30 runs after it, at 03:30.
        assertEquals(at(newYork, 2026, 3, 8, 3, 30), TaskTiming.nextOnClock(half, at(newYork, 2026, 3, 8, 1, 50), newYork))
        // After it, 02:30 is behind on the clock: tomorrow's, at 02:30.
        assertEquals(at(newYork, 2026, 3, 9, 2, 30), TaskTiming.nextOnClock(half, at(newYork, 2026, 3, 8, 3, 10), newYork))
        // 01:30 happens twice on 1 November: the first time, or the second once the first has passed.
        val oneThirty = 60 + 30
        val firstPass = Instant.parse("2026-11-01T05:10:00Z")
        val secondPass = Instant.parse("2026-11-01T06:10:00Z")
        assertEquals(Instant.parse("2026-11-01T05:30:00Z"), TaskTiming.nextOnClock(oneThirty, firstPass, newYork))
        assertEquals(Instant.parse("2026-11-01T06:30:00Z"), TaskTiming.nextOnClock(oneThirty, secondPass, newYork))
    }
}
