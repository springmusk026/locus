package dev.locus.core.model

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Repeating reminders' arithmetic (docs/design/phone-integrations.md, "Repeating reminders"): month ends, clock changes, ends. */
class RecurrenceTest {
    private val lisbon = ZoneId.of("Europe/Lisbon")
    private val newYork = ZoneId.of("America/New_York")
    private val hour = 60 * 60 * 1000L

    private fun rule(unit: RepeatUnit, start: String, every: Int = 1, days: List<Int> = emptyList(), count: Int? = null, until: String? = null, zone: ZoneId = lisbon) =
        ReminderRepeat(unit, every, days, count, until, start = start, startAt = LocalDateTime.parse(start).atZone(zone).toInstant().toEpochMilli())

    /** The first [n] times of [repeat], from its start, as wall-clock strings in [zone]. */
    private fun times(repeat: ReminderRepeat, n: Int, zone: ZoneId = lisbon): List<String> {
        var r = repeat
        var local: LocalDateTime? = r.startLocal()
        var at = r.startAt
        val out = mutableListOf(Instant.ofEpochMilli(at).atZone(zone).toLocalDateTime().toString())
        while (out.size < n) {
            val next = Recurrence.next(r, local, at, zone) ?: break
            r = r.copy(done = r.done + 1)
            local = next.local
            at = next.at
            out += Instant.ofEpochMilli(at).atZone(zone).toLocalDateTime().toString()
        }
        return out
    }

    @Test
    fun `monthly on the 31st uses a shorter month's last day and comes back to the 31st`() {
        val r = rule(RepeatUnit.MONTHS, "2027-01-31T09:00")
        assertEquals(
            listOf("2027-01-31T09:00", "2027-02-28T09:00", "2027-03-31T09:00", "2027-04-30T09:00", "2027-05-31T09:00"),
            times(r, 5),
        )
        // A leap year's February has the 29th.
        assertEquals("2028-02-29T09:00", times(rule(RepeatUnit.MONTHS, "2028-01-31T09:00"), 2)[1])
        // Every 3 months from 30 November: February's end, then the 30th again.
        assertEquals(listOf("2026-11-30T08:00", "2027-02-28T08:00", "2027-05-30T08:00"), times(rule(RepeatUnit.MONTHS, "2026-11-30T08:00", every = 3), 3))
    }

    @Test
    fun `a daily reminder keeps its wall-clock time across both clock changes`() {
        // Lisbon goes from 01:00 to 02:00 on 28 March 2027 and back on 31 October 2027.
        val spring = times(rule(RepeatUnit.DAYS, "2027-03-27T09:00"), 3)
        assertEquals(listOf("2027-03-27T09:00", "2027-03-28T09:00", "2027-03-29T09:00"), spring)
        val r = rule(RepeatUnit.DAYS, "2027-03-27T09:00")
        val second = Recurrence.next(r, r.startLocal(), r.startAt, lisbon)
        assertNotNull(second)
        // 23 real hours across the spring change, 25 across the autumn one.
        assertEquals(23 * hour, second.at - r.startAt)
        val autumn = rule(RepeatUnit.DAYS, "2027-10-30T09:00")
        assertEquals(25 * hour, Recurrence.next(autumn, autumn.startLocal(), autumn.startAt, lisbon)!!.at - autumn.startAt)
    }

    @Test
    fun `a time the clocks skip moves on by the gap that day only, and a doubled time takes the earlier`() {
        // 01:30 doesn't exist in Lisbon on 28 March 2027: it is 02:30 that day, 01:30 again the next.
        val r = rule(RepeatUnit.DAYS, "2027-03-27T01:30")
        assertEquals(listOf("2027-03-27T01:30", "2027-03-28T02:30", "2027-03-29T01:30"), times(r, 3))
        // 01:30 happens twice on 31 October 2027: the first one (still summer time, UTC+1).
        val autumn = rule(RepeatUnit.DAYS, "2027-10-30T01:30")
        val next = Recurrence.next(autumn, autumn.startLocal(), autumn.startAt, lisbon)!!
        assertEquals(Instant.parse("2027-10-31T00:30:00Z").toEpochMilli(), next.at)
    }

    @Test
    fun `hours are real hours across a clock change`() {
        val r = rule(RepeatUnit.HOURS, "2027-03-28T00:00", every = 1)
        // 00:00, then 02:00 (01:00 is skipped by the clock), 03:00: one real hour apart each.
        assertEquals(listOf("2027-03-28T00:00", "2027-03-28T02:00", "2027-03-28T03:00"), times(r, 3))
        val n = Recurrence.next(r, null, r.startAt, lisbon)!!
        assertEquals(hour, n.at - r.startAt)
        assertNull(n.local)
    }

    @Test
    fun `weekdays skip the weekend and weekly can pick days and skip weeks`() {
        // Friday 2026-12-11.
        val weekdays = rule(RepeatUnit.WEEKS, "2026-12-11T08:00", days = ReminderRepeat.WEEKDAYS)
        assertEquals(listOf("2026-12-11T08:00", "2026-12-14T08:00", "2026-12-15T08:00"), times(weekdays, 3))
        // Every other week on Monday and Thursday, from Thursday 2026-12-10.
        val other = rule(RepeatUnit.WEEKS, "2026-12-10T18:30", every = 2, days = listOf(1, 4))
        assertEquals(listOf("2026-12-10T18:30", "2026-12-21T18:30", "2026-12-24T18:30", "2027-01-04T18:30"), times(other, 4))
        // No days given: the start's weekday.
        assertEquals(listOf("2026-12-10T07:00", "2026-12-17T07:00"), times(rule(RepeatUnit.WEEKS, "2026-12-10T07:00"), 2))
    }

    @Test
    fun `the first time moves to a day the rule allows`() {
        val saturday = LocalDateTime.parse("2026-12-12T08:00")
        assertEquals(LocalDateTime.parse("2026-12-14T08:00"), Recurrence.firstOnOrAfter(ReminderRepeat(RepeatUnit.WEEKS, days = ReminderRepeat.WEEKDAYS), saturday))
        assertEquals(saturday, Recurrence.firstOnOrAfter(ReminderRepeat(RepeatUnit.DAYS), saturday))
        assertEquals(saturday, Recurrence.firstOnOrAfter(ReminderRepeat(RepeatUnit.WEEKS), saturday))
    }

    @Test
    fun `a series ends after its count or its last date`() {
        assertEquals(3, times(rule(RepeatUnit.DAYS, "2026-12-10T09:00", count = 3), 10).size)
        val untilDate = times(rule(RepeatUnit.DAYS, "2026-12-10T09:00", every = 2, until = "2026-12-15"), 10)
        assertEquals(listOf("2026-12-10T09:00", "2026-12-12T09:00", "2026-12-14T09:00"), untilDate)
        // The last date is inclusive.
        assertEquals(2, times(rule(RepeatUnit.DAYS, "2026-12-10T09:00", until = "2026-12-11"), 10).size)
        assertEquals(1, times(rule(RepeatUnit.DAYS, "2026-12-10T09:00", count = 1), 10).size)
        assertEquals(2, rule(RepeatUnit.DAYS, "2026-12-10T09:00", count = 3).left)
    }

    @Test
    fun `wall-clock times follow the zone they are worked out in`() {
        val r = rule(RepeatUnit.DAYS, "2026-12-10T09:00")
        val inNewYork = Recurrence.next(r, r.startLocal(), r.startAt, newYork)!!
        assertEquals("2026-12-11T09:00", Instant.ofEpochMilli(inNewYork.at).atZone(newYork).toLocalDateTime().toString())
    }

    @Test
    fun `rules that can't be used are named`() {
        assertNull(Recurrence.problem(ReminderRepeat(RepeatUnit.DAYS, every = 3)))
        assertNotNull(Recurrence.problem(ReminderRepeat(RepeatUnit.DAYS, every = 0)))
        assertNotNull(Recurrence.problem(ReminderRepeat(RepeatUnit.HOURS, every = 25)))
        assertNotNull(Recurrence.problem(ReminderRepeat(RepeatUnit.DAYS, days = listOf(1))))
        assertNotNull(Recurrence.problem(ReminderRepeat(RepeatUnit.WEEKS, days = listOf(8))))
        assertNotNull(Recurrence.problem(ReminderRepeat(RepeatUnit.DAYS, count = 0)))
        assertNotNull(Recurrence.problem(ReminderRepeat(RepeatUnit.DAYS, until = "31/12/2026")))
    }
}
