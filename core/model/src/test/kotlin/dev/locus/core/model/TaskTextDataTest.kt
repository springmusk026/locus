package dev.locus.core.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A task's conditions, its trigger's summary and its history titles are data the Tasks screen words in the
 * app's language; their English is what the model and the logs read, exactly as before.
 */
class TaskTextDataTest {

    @Test
    fun `conditions are a list of parts, and their English is as before`() {
        assertEquals(listOf(TaskCondition.BATTERY_NOT_LOW), TaskConditions().parts)
        assertEquals("Only while the battery isn't low", TaskConditions().summary)
        val both = TaskConditions(requiresCharging = true, unmeteredOnly = true)
        assertEquals(listOf(TaskCondition.CHARGING, TaskCondition.UNMETERED), both.parts)
        assertEquals("Only when charging, on Wi-Fi", both.summary)
        assertEquals(emptyList(), TaskConditions.LEGACY.parts)
        assertEquals("Any time", TaskConditions.LEGACY.summary)
    }

    @Test
    fun `a trigger's summary is data whose English is the summary`() {
        val calendar = TaskTrigger(TriggerSource.CALENDAR, contains = " standup ", calendar = "Work", minutesBefore = 10)
        assertEquals(
            TriggerSummary(TriggerSummary.Start.CalendarBefore(10), listOf(TriggerSummary.Filter.With("standup"), TriggerSummary.Filter.InCalendar("Work"))),
            calendar.summaryData,
        )
        assertEquals("10 min before a calendar entry with “standup” in Work", calendar.summary)
        assertEquals("When a calendar entry starts", TaskTrigger(TriggerSource.CALENDAR, minutesBefore = 0).summary)
        assertEquals(
            "When an ntfy message arrives on ntfy.sh/alerts with “failed”",
            TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/alerts/", contains = "failed").summary,
        )
        assertEquals("When an ntfy message arrives", TaskTrigger(TriggerSource.NTFY).summary)
        assertEquals("When mail arrives from “github” about “merged”", TaskTrigger(TriggerSource.MAIL, from = "github", contains = "merged").summary)
        assertEquals("When another app sends “left-home”", TaskTrigger(TriggerSource.APP, eventName = "left-home").summary)
        assertEquals("When another app sends an event", TaskTrigger(TriggerSource.APP).summary)
    }

    @Test
    fun `a grouped history title says the count with the right plural, and old ones still read`() {
        assertEquals("3 calendar entries", TriggerTitle.Grouped(TriggerSource.CALENDAR, 3).english)
        assertEquals("4 events from other apps", TriggerTitle.Grouped(TriggerSource.APP, 4).english)
        assertEquals("2 ntfy messages", TriggerTitle.Grouped(TriggerSource.NTFY, 2).english)
        TriggerSource.entries.forEach { s ->
            assertEquals(TriggerTitle.Grouped(s, 5), TriggerTitle.parse(s, TriggerTitle.Grouped(s, 5).english))
            // What earlier versions stored: the noun with an "s".
            assertEquals(TriggerTitle.Grouped(s, 3), TriggerTitle.parse(s, "3 ${s.noun}s"))
        }
        assertEquals(TriggerTitle.Grouped(TriggerSource.CALENDAR, 3), TriggerTitle.parse(TriggerSource.CALENDAR, "3 calendar entrys"))
    }

    @Test
    fun `a title with more events after it reads back, and an event's own title is left as it is`() {
        assertEquals("Backup failed (+2 more)", TriggerTitle.WithMore("Backup failed", 2).english)
        assertEquals(TriggerTitle.WithMore("Backup failed", 2), TriggerTitle.parse(TriggerSource.NTFY, "Backup failed (+2 more)"))
        assertNull(TriggerTitle.parse(TriggerSource.NTFY, "Backup failed"))
        assertNull(TriggerTitle.parse(TriggerSource.NTFY, "3 calendar entries"))
        assertNull(TriggerTitle.parse(TriggerSource.CALENDAR, "Standup"))
    }
}
