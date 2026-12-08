package dev.locus.core.data.device

import dev.locus.core.agent.ToolException
import dev.locus.core.model.DeviceIntegrations
import dev.locus.core.model.Reminder
import dev.locus.core.model.ReminderRepeat
import dev.locus.core.model.RepeatUnit
import dev.locus.core.testing.FakeReminderAlarms
import dev.locus.core.testing.FakeReminderNotifier
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Repeating reminders end to end (docs/design/phone-integrations.md, "Repeating reminders"). */
class RepeatingRemindersTest {
    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() = scope.cancel()

    private val zone = ZoneId.of("Europe/Lisbon")
    private var now = millis("2026-11-06T08:00")
    private val minute = 60_000L

    private fun millis(local: String, z: ZoneId = zone) = LocalDateTime.parse(local).atZone(z).toInstant().toEpochMilli()
    private fun local(at: Long, z: ZoneId = zone) = Instant.ofEpochMilli(at).atZone(z).toLocalDateTime().toString()

    private fun graph() = TestGraph(scope).also { g -> g.reminders.clock = { now }; g.reminders.zone = { zone } }

    private fun args(vararg pairs: Pair<String, Any>) = JsonObject(
        pairs.associate { (k, v) ->
            k to when (v) {
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        },
    )

    private suspend fun TestGraph.series(id: String): Reminder? = settingsRepository.current().reminders.firstOrNull { it.id == id }

    @Test
    fun `a daily reminder shows a copy each day and the series moves on`() = runBlocking<Unit> {
        val g = graph()
        val r = g.reminders.add("Vitamins", millis("2026-11-06T09:00"), localAt = LocalDateTime.parse("2026-11-06T09:00"), repeat = ReminderRepeat(RepeatUnit.DAYS))
        assertEquals("2026-11-06T09:00", r.repeat?.start)
        now = millis("2026-11-06T09:00")
        g.reminders.fire(r.id)
        // The notification is a shown copy with its own id; the series is upcoming at tomorrow 9:00.
        val copy = g.reminderNotifier.shown.single()
        assertEquals(r.id, copy.seriesId)
        assertNull(copy.repeat)
        val series = assertNotNull(g.series(r.id))
        assertTrue(series.upcoming)
        assertEquals("2026-11-07T09:00", local(series.at))
        assertEquals(series.at, g.reminderAlarms.scheduled[r.id])
        // The notification knows the series goes on (Stop repeating, the next time).
        assertEquals(r.id, g.reminderNotifier.series[copy.id]?.id)
        // Done on the copy leaves the series alone.
        g.reminders.done(copy.id)
        assertNotNull(g.series(r.id))
    }

    @Test
    fun `days missed while the phone was off are skipped, and count towards times`() = runBlocking<Unit> {
        val g = graph()
        val r = g.reminders.add("Water plants", millis("2026-11-06T09:00"), localAt = LocalDateTime.parse("2026-11-06T09:00"), repeat = ReminderRepeat(RepeatUnit.DAYS, count = 5))
        // Off for three days: one late notification, then the next day's time.
        now = millis("2026-11-09T12:00")
        val afterBoot = Reminders(g.settingsRepository, FakeReminderAlarms(), FakeReminderNotifier()).also { it.clock = { now }; it.zone = { zone } }
        afterBoot.rescheduleAll()
        afterBoot.fire(r.id)
        val series = assertNotNull(g.series(r.id))
        assertEquals("2026-11-10T09:00", local(series.at))
        // The 6th, 7th, 8th and 9th have gone by, so the 10th is the fifth and last.
        assertEquals(4, series.repeat?.done)
        assertEquals(0, series.repeat?.left)
        now = millis("2026-11-10T09:00")
        afterBoot.fire(r.id)
        assertNull(g.series(r.id), "ended after five")
    }

    @Test
    fun `a daily reminder stays at 9 across the clock change and in a new time zone`() = runBlocking<Unit> {
        val g = graph()
        now = millis("2027-03-27T08:00")
        val r = g.reminders.add("Walk", millis("2027-03-27T09:00"), localAt = LocalDateTime.parse("2027-03-27T09:00"), repeat = ReminderRepeat(RepeatUnit.DAYS))
        now = millis("2027-03-27T09:00")
        g.reminders.fire(r.id)
        assertEquals("2027-03-28T09:00", local(g.series(r.id)!!.at))
        // Flying to New York: tomorrow's time becomes 9:00 there.
        val newYork = ZoneId.of("America/New_York")
        g.reminders.zone = { newYork }
        g.reminders.rescheduleAll()
        assertEquals("2027-03-28T09:00", local(g.series(r.id)!!.at, newYork))
    }

    @Test
    fun `skip next moves one time on, and the last skip ends the series`() = runBlocking<Unit> {
        val g = graph()
        val r = g.reminders.add("Standup", millis("2026-11-06T09:00"), localAt = LocalDateTime.parse("2026-11-06T09:00"), repeat = ReminderRepeat(RepeatUnit.WEEKS, days = ReminderRepeat.WEEKDAYS, count = 2))
        // Friday the 6th, then Monday the 9th.
        val moved = assertNotNull(g.reminders.skipNext(r.id))
        assertEquals("2026-11-09T09:00", local(moved.at))
        assertEquals(moved.at, g.reminderAlarms.scheduled[r.id])
        assertNull(g.reminders.skipNext(r.id))
        assertNull(g.series(r.id))
        assertTrue(r.id !in g.reminderAlarms.scheduled)
    }

    @Test
    fun `a repeat can be added, changed and removed from the next time on`() = runBlocking<Unit> {
        val g = graph()
        val r = g.reminders.add("Rent", millis("2026-11-30T10:00"), localAt = LocalDateTime.parse("2026-11-30T10:00"))
        val monthly = assertNotNull(g.reminders.setRepeat(r.id, ReminderRepeat(RepeatUnit.MONTHS)))
        assertEquals("2026-11-30T10:00", monthly.repeat?.start)
        assertEquals(1, g.settingsRepository.current().reminders.size)
        assertFailsWith<IllegalArgumentException> { g.reminders.setRepeat(r.id, ReminderRepeat(RepeatUnit.DAYS, until = "2026-11-01")) }
        // Unchanged after a refused rule.
        assertEquals(RepeatUnit.MONTHS, g.series(r.id)?.repeat?.unit)
        val once = assertNotNull(g.reminders.setRepeat(r.id, null))
        assertNull(once.repeat)
        assertEquals(r.at, once.at)
    }

    @Test
    fun `stop repeating ends the series and clears that time`() = runBlocking<Unit> {
        val g = graph()
        val r = g.reminders.add("Meds", now + 30 * minute, repeat = ReminderRepeat(RepeatUnit.HOURS, every = 8))
        now += 30 * minute
        g.reminders.fire(r.id)
        val copy = g.reminderNotifier.shown.single()
        assertEquals(now + 8 * 60 * minute, g.series(r.id)!!.at)
        // Snoozing the copy keeps the series; it still says the series goes on when it shows again.
        g.reminders.snooze(copy.id)
        now += Reminder.SNOOZE_MS
        g.reminders.fire(copy.id)
        assertEquals(r.id, g.reminderNotifier.series[copy.id]?.id)
        g.reminders.stopSeries(copy.id)
        assertTrue(g.settingsRepository.current().reminders.isEmpty())
        assertTrue(g.reminderAlarms.scheduled.isEmpty())
    }

    @Test
    fun `remind_me takes a repeat, and reminder_cancel can skip only the next time`() = runBlocking<Unit> {
        val g = graph()
        val tools = reminderTools(g.reminders, zone = { zone }, now = { now }).associateBy { it.spec.name }
        val remind = tools.getValue(DeviceIntegrations.REMIND_ME)
        // Saturday: weekdays start on Monday.
        now = millis("2026-11-07T08:00")
        val result = remind.execute(args("text" to "Gym", "at" to "2026-11-07T18:00", "repeat" to "weekdays", "times" to 10))
        assertTrue("every weekday" in result.content && "Mon 9 Nov 2026, 18:00" in result.content, result.content)
        val saved = g.settingsRepository.current().reminders.single()
        assertEquals("2026-11-09T18:00", local(saved.at))
        remind.execute(args("text" to "Bins", "at" to "2026-11-10T07:00", "repeat" to "weekly", "on_days" to "tue,fri", "every" to 2))
        remind.execute(args("text" to "Pay card", "at" to "2026-11-30T09:00", "repeat" to "monthly", "until" to "2027-06-30"))
        val list = tools.getValue(DeviceIntegrations.REMINDERS_LIST).execute(JsonObject(emptyMap())).content
        assertTrue("repeats every 2 weeks on Tue, Fri" in list, list)
        assertTrue("repeats every month on day 30 (a shorter month's last day), until 2027-06-30" in list, list)
        assertTrue("repeats every weekday, 9 more times" in list, list)
        // Arguments that don't fit are refused, not ignored.
        assertFailsWith<ToolException> { remind.execute(args("text" to "x", "in_minutes" to 5, "repeat" to "yearly")) }
        assertFailsWith<ToolException> { remind.execute(args("text" to "x", "in_minutes" to 5, "times" to 3)) }
        assertFailsWith<ToolException> { remind.execute(args("text" to "x", "in_minutes" to 5, "repeat" to "daily", "on_days" to "mon")) }
        assertFailsWith<ToolException> { remind.execute(args("text" to "x", "in_minutes" to 5, "repeat" to "weekly", "on_days" to "someday")) }
        assertFailsWith<ToolException> { remind.execute(args("text" to "x", "in_minutes" to 5, "repeat" to "daily", "every" to 0)) }

        val cancel = tools.getValue(DeviceIntegrations.REMINDER_CANCEL)
        val skipped = cancel.execute(args("id" to saved.id.take(8), "only_next" to true)).content
        assertTrue("next time is Tue 10 Nov 2026, 18:00" in skipped, skipped)
        assertNotNull(g.series(saved.id))
        assertTrue("every time after it" in cancel.execute(args("id" to saved.id.take(8))).content)
        assertNull(g.series(saved.id))
    }

    @Test
    fun `a one-off reminder from an older version loads and fires as before`() = runBlocking<Unit> {
        val g = graph()
        val r = g.reminders.add("Old", now + minute)
        now += minute
        g.reminders.fire(r.id)
        assertEquals(r.id, g.reminderNotifier.shown.single().id)
        assertNull(g.reminderNotifier.series[r.id])
    }
}
