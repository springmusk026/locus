package dev.locus.core.data.tasks.triggers

import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Why an event didn't match is data the Tasks screen words; its English is what the filter said before. */
class TriggerMismatchTest {
    private fun event(source: TriggerSource, text: String, priority: Int? = null, calendar: String? = null, from: String? = null, name: String? = null) =
        IncomingEvent(source, "k", 0, text, text, text, priority = priority, calendar = calendar, from = from, eventName = name)

    @Test
    fun `each reason is data with the filter's English`() {
        val cases = listOf(
            TriggerRules.mismatchOf(TaskTrigger(TriggerSource.NTFY, contains = "backup"), event(TriggerSource.NTFY, "deploy")) to
                (TriggerMismatch.MissingWord("backup") to "it doesn't mention “backup”"),
            TriggerRules.mismatchOf(TaskTrigger(TriggerSource.CALENDAR, calendar = "Work"), event(TriggerSource.CALENDAR, "x", calendar = "Family")) to
                (TriggerMismatch.OtherCalendar to "it's in another calendar"),
            TriggerRules.mismatchOf(TaskTrigger(TriggerSource.NTFY, minPriority = 4), event(TriggerSource.NTFY, "x", priority = 2)) to
                (TriggerMismatch.LowPriority(2, 4) to "its priority is 2, below 4"),
            TriggerRules.mismatchOf(TaskTrigger(TriggerSource.MAIL, from = "github"), event(TriggerSource.MAIL, "x", from = "eve@phish.example")) to
                (TriggerMismatch.OtherSender to "it's from someone else"),
            TriggerRules.mismatchOf(TaskTrigger(TriggerSource.APP, eventName = "left-home"), event(TriggerSource.APP, "x", name = "arrived")) to
                (TriggerMismatch.OtherEvent("arrived") to "it's another event (“arrived”)"),
        )
        cases.forEach { (got, want) ->
            assertEquals(want.first, got)
            assertEquals(want.second, got?.english)
        }
        assertEquals("the app isn't allowed", TriggerMismatch.AppNotAllowed.english)
        assertNull(TriggerRules.mismatchOf(TaskTrigger(TriggerSource.NTFY), event(TriggerSource.NTFY, "anything")))
    }

    @Test
    fun `the English form is the data's English`() {
        val t = TaskTrigger(TriggerSource.NTFY, contains = "backup")
        val e = event(TriggerSource.NTFY, "deploy")
        assertEquals(TriggerRules.mismatchOf(t, e)?.english, TriggerRules.mismatch(t, e))
    }
}
