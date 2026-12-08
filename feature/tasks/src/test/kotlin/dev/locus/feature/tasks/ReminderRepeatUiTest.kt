package dev.locus.feature.tasks

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.model.Reminder
import dev.locus.core.model.ReminderRepeat
import dev.locus.core.model.RepeatUnit
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The reminder sheet's repeat editor and the rows' repeat line (docs/design/phone-integrations.md, "Repeating reminders"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReminderRepeatUiTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources
    private val zone = ZoneId.of("Europe/Lisbon")
    private fun at(local: String) = LocalDateTime.parse(local).atZone(zone).toInstant().toEpochMilli()
    private fun local(millis: Long) = Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime().toString()

    private fun series(rule: ReminderRepeat, start: String) = rule.copy(start = start, startAt = at(start))

    @Test
    fun `the draft makes the rule the user picked, and refuses what can't be used`() {
        assertNull(RepeatDraft().rule())
        assertTrue(RepeatDraft().valid)
        assertEquals(ReminderRepeat(RepeatUnit.WEEKS, days = ReminderRepeat.WEEKDAYS), RepeatDraft(RepeatKind.WEEKDAYS, every = "7").rule())
        assertEquals(ReminderRepeat(RepeatUnit.DAYS, every = 3, count = 5), RepeatDraft(RepeatKind.DAILY, every = "3", end = RepeatEnd.AFTER, count = "5").rule())
        assertEquals(ReminderRepeat(RepeatUnit.HOURS, every = 8), RepeatDraft(RepeatKind.HOURLY, every = "8", count = "").rule())
        assertEquals(listOf(1, 4), RepeatDraft(RepeatKind.WEEKLY, days = setOf(4, 1)).rule()?.days)
        assertFalse(RepeatDraft(RepeatKind.DAILY, every = "").valid)
        assertFalse(RepeatDraft(RepeatKind.HOURLY, every = "30").valid)
        assertFalse(RepeatDraft(RepeatKind.DAILY, end = RepeatEnd.AFTER, count = "0").valid)
        assertFalse(RepeatDraft(RepeatKind.DAILY, end = RepeatEnd.ON_DATE).valid)
        assertEquals("2027-01-31", RepeatDraft(RepeatKind.MONTHLY, end = RepeatEnd.ON_DATE, until = LocalDate.of(2027, 1, 31)).rule()?.until)
    }

    @Test
    fun `a series opens with its rule, and after N shows what is left`() {
        val r = Reminder("a", "Gym", at("2026-11-09T18:00"), repeat = series(ReminderRepeat(RepeatUnit.WEEKS, days = ReminderRepeat.WEEKDAYS, count = 10, done = 3), "2026-11-04T18:00"))
        val d = RepeatDraft.of(r)
        assertEquals(RepeatKind.WEEKDAYS, d.kind)
        assertEquals(RepeatEnd.AFTER, d.end)
        assertEquals("7", d.count)
        assertEquals(RepeatKind.ONCE, RepeatDraft.of(Reminder("b", "Tea", 0)).kind)
    }

    @Test
    fun `the preview starts on a day the rule allows`() {
        // Saturday at 18:00, weekdays: Monday, Tuesday, Wednesday.
        val r = Reminder("a", "Gym", at("2026-11-07T18:00"), localAt = "2026-11-07T18:00")
        assertEquals(listOf("2026-11-09T18:00", "2026-11-10T18:00", "2026-11-11T18:00"), previewTimes(r, RepeatDraft(RepeatKind.WEEKDAYS), zone).map(::local))
        // Monthly from 31 January: February's last day.
        val rent = Reminder("b", "Rent", at("2027-01-31T10:00"), localAt = "2027-01-31T10:00")
        assertEquals(listOf("2027-01-31T10:00", "2027-02-28T10:00", "2027-03-31T10:00"), previewTimes(rent, RepeatDraft(RepeatKind.MONTHLY), zone).map(::local))
        // An end before the first time: nothing.
        assertTrue(previewTimes(r, RepeatDraft(RepeatKind.DAILY, end = RepeatEnd.ON_DATE, until = LocalDate.of(2026, 11, 1)), zone).isEmpty())
    }

    @Test
    fun `the row says how it repeats`() {
        assertEquals("Every day", repeatSummary(res, series(ReminderRepeat(RepeatUnit.DAYS), "2026-11-06T09:00"), zone))
        assertEquals("Every 3 days · 4 more times", repeatSummary(res, series(ReminderRepeat(RepeatUnit.DAYS, every = 3, count = 5), "2026-11-06T09:00"), zone))
        assertEquals("Every weekday · last time", repeatSummary(res, series(ReminderRepeat(RepeatUnit.WEEKS, days = ReminderRepeat.WEEKDAYS, count = 1), "2026-11-06T09:00"), zone))
        assertEquals("Every 2 weeks on Tue, Fri", repeatSummary(res, series(ReminderRepeat(RepeatUnit.WEEKS, every = 2, days = listOf(5, 2)), "2026-11-06T09:00"), zone))
        assertEquals("Every month on day 31 · until Jun 30", repeatSummary(res, series(ReminderRepeat(RepeatUnit.MONTHS, until = "2027-06-30"), "2027-01-31T09:00"), zone))
        assertEquals("Every 8 hours", repeatSummary(res, series(ReminderRepeat(RepeatUnit.HOURS, every = 8), "2026-11-06T09:00"), zone))
    }

    @Test
    @Config(qualifiers = "b+zh+Hans")
    fun `in Chinese every one has its own words`() {
        assertEquals("每天", repeatSummary(res, series(ReminderRepeat(RepeatUnit.DAYS), "2026-11-06T09:00"), zone))
        assertEquals("每 3 天 · 还剩 4 次", repeatSummary(res, series(ReminderRepeat(RepeatUnit.DAYS, every = 3, count = 5), "2026-11-06T09:00"), zone))
    }
}
