package dev.locus.core.data.tasks

import dev.locus.core.data.widget.WidgetNext
import dev.locus.core.data.widget.nextTaskRun
import dev.locus.core.model.ScheduledTask
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals

/** A task at a time of day keeps its weekday when it is set up again or runs after the phone moved to another zone (#854). */
class TaskTimingZonesTest {
    private val newYork = ZoneId.of("America/New_York")
    private val paris = ZoneId.of("Europe/Paris")
    private val london = ZoneId.of("Europe/London")
    private val kathmandu = ZoneId.of("Asia/Kathmandu")
    private val auckland = ZoneId.of("Pacific/Auckland")
    private val honolulu = ZoneId.of("Pacific/Honolulu")
    private val seven = 7 * 60
    private val week = 7

    private fun at(zone: ZoneId, y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, zone).toInstant()

    private fun local(i: Instant, zone: ZoneId) = i.atZone(zone).toLocalDateTime().toString()

    @Test
    fun `a weekly task planned in New York for Sunday and edited on Tuesday in Paris stays on Sunday`() {
        val sunday = at(newYork, 2026, 5, 10, 7)
        val tuesday = at(paris, 2026, 5, 5, 12)
        assertEquals(LocalDate.of(2026, 5, 10), plannedDay(seven, sunday, paris))
        assertEquals("2026-05-10T07:00", local(TaskTiming.resume(seven, sunday, tuesday, paris, week), paris))
        // Through what an edit or a restart calls, with the period.
        assertEquals(seven to at(paris, 2026, 5, 10, 7), TaskTiming.dailyRun(10_080, null, seven, sunday, tuesday, paris))
    }

    @Test
    fun `Sunday 22 00 in New York is Monday in Paris, and still Sunday's run`() {
        val ten = 22 * 60
        val sunday = at(newYork, 2026, 5, 10, 22)
        assertEquals("2026-05-11T04:00", local(sunday, paris))
        assertEquals("2026-05-10T22:00", local(TaskTiming.resume(ten, sunday, at(paris, 2026, 5, 5, 12), paris, week), paris))
        // The run after it, worked out in Paris once it ran: the next Sunday, not Monday.
        assertEquals("2026-05-17T22:00", local(TaskTiming.next(ten, week, sunday, sunday.plusSeconds(60), paris), paris))
    }

    @Test
    fun `moving west keeps the weekday too`() {
        val sunday = at(paris, 2026, 5, 10, 7)
        assertEquals("2026-05-10T07:00", local(TaskTiming.resume(seven, sunday, at(newYork, 2026, 5, 5, 12), newYork, week), newYork))
        // Monday 00:30 in Paris is Sunday 18:30 in New York.
        val half = 30
        val monday = at(paris, 2026, 5, 11, 0, 30)
        assertEquals("2026-05-11T00:30", local(TaskTiming.resume(half, monday, at(newYork, 2026, 5, 5, 12), newYork, week), newYork))
        assertEquals("2026-05-18T00:30", local(TaskTiming.next(half, week, monday, monday.plusSeconds(60), newYork), newYork))
    }

    @Test
    fun `a run planned at a quarter-hour offset keeps its day`() {
        // Monday 03:00 in Kathmandu (+5:45) is Sunday 22:15 in London.
        val three = 3 * 60
        val monday = at(kathmandu, 2026, 5, 11, 3)
        assertEquals("2026-05-10T22:15", local(monday, london))
        assertEquals("2026-05-11T03:00", local(TaskTiming.resume(three, monday, at(london, 2026, 5, 5, 12), london, week), london))
        assertEquals("2026-05-18T03:00", local(TaskTiming.next(three, week, monday, monday.plusSeconds(60), london), london))
    }

    @Test
    fun `a run planned in Auckland's summer keeps its day in London and in Honolulu`() {
        // Monday 06:00 at +13:00 is Sunday 17:00 in London, which also reads as Sunday 06:00 at -11:00.
        val six = 6 * 60
        val monday = at(auckland, 2027, 1, 11, 6)
        assertEquals("2027-01-10T17:00", local(monday, london))
        assertEquals(LocalDate.of(2027, 1, 11), plannedDay(six, monday, london))
        assertEquals(LocalDate.of(2027, 1, 11), plannedDay(six, monday, honolulu))
        assertEquals("2027-01-11T06:00", local(TaskTiming.resume(six, monday, at(london, 2027, 1, 5, 12), london, week), london))
        assertEquals("2027-01-18T06:00", local(TaskTiming.next(six, week, monday, monday.plusSeconds(60), honolulu), honolulu))
    }

    @Test
    fun `a weekly time in the skipped hour, planned after the jump, stays on its Sunday`() {
        // Sunday 8 March 2026: New York's clocks jump from 02:00 to 03:00, so 02:30 runs at 03:30.
        val half = 2 * 60 + 30
        val sunday = TaskTiming.first(half, at(newYork, 2026, 3, 7, 12), newYork)
        assertEquals("2026-03-08T03:30", local(sunday, newYork))
        assertEquals(sunday, TaskTiming.resume(half, sunday, at(newYork, 2026, 3, 3, 12), newYork, week))
        assertEquals("2026-03-15T02:30", local(TaskTiming.next(half, week, sunday, sunday.plusSeconds(60), newYork), newYork))
        // In Paris, where the clocks haven't changed yet, it is still that Sunday's run.
        assertEquals(LocalDate.of(2026, 3, 8), plannedDay(half, sunday, paris))
    }

    @Test
    fun `set up again while its run is going, or weeks later, it keeps its weekday`() {
        val sunday = at(newYork, 2026, 5, 10, 7)
        assertEquals(at(newYork, 2026, 5, 17, 7), TaskTiming.resume(seven, sunday, at(newYork, 2026, 5, 10, 7, 5), newYork, week))
        // A restore weeks later: the next Sunday, not the next morning.
        assertEquals(at(newYork, 2026, 5, 31, 7), TaskTiming.resume(seven, sunday, at(newYork, 2026, 5, 27, 12), newYork, week))
        // Every 2 days from the day it was planned.
        assertEquals(at(newYork, 2026, 5, 14, 7), TaskTiming.resume(seven, sunday, at(newYork, 2026, 5, 13, 12), newYork, 2))
    }

    @Test
    fun `set up again while its run is going after a move west, it doesn't run again that day`() {
        // Planned for 07:00 in Paris, 01:00 in New York: 07:00 is still ahead there, but this day's run has gone out.
        val sunday = at(paris, 2026, 5, 10, 7)
        val going = sunday.plusSeconds(300)
        assertEquals("2026-05-11T07:00", local(TaskTiming.resume(seven, sunday, going, newYork, 1), newYork))
        assertEquals("2026-05-17T07:00", local(TaskTiming.resume(seven, sunday, going, newYork, week), newYork))
    }

    @Test
    fun `after a move east past its time, the planned run stays, so an edit doesn't skip it`() {
        // 07:00 in New York is 13:00 in Paris; it is 09:00 there, so 07:00 has passed but the run hasn't.
        val sunday = at(newYork, 2026, 5, 10, 7)
        assertEquals(sunday, TaskTiming.resume(seven, sunday, at(paris, 2026, 5, 10, 9), paris, week))
        // Once it ran, the next one is at 07:00 in Paris, a week on.
        assertEquals("2026-05-17T07:00", local(TaskTiming.next(seven, week, sunday, sunday.plusSeconds(60), paris), paris))
    }

    @Test
    fun `the widget shows what the scheduler runs next after a move`() {
        val ten = 22 * 60
        val sunday = at(newYork, 2026, 5, 10, 22)
        val task = ScheduledTask("w", "Weekly review", "prompt", 10_080, true, null, null)
        val slot = DailySlot(ten, sunday.toEpochMilli())
        // While it's ahead: the run that is enqueued.
        val before = at(paris, 2026, 5, 10, 12).toEpochMilli()
        assertEquals(WidgetNext("Weekly review", sunday.toEpochMilli()), nextTaskRun(listOf(task), { slot }, before, paris))
        // Once it has passed: the one TaskWorker enqueues after it, next Sunday at 22:00 in Paris.
        val after = at(paris, 2026, 5, 11, 9).toEpochMilli()
        assertEquals(WidgetNext("Weekly review", at(paris, 2026, 5, 17, 22).toEpochMilli()), nextTaskRun(listOf(task), { slot }, after, paris))
    }
}
