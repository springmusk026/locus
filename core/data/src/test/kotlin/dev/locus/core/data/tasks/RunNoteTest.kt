package dev.locus.core.data.tasks

import org.junit.Test
import kotlin.test.assertEquals

/** A run's stored prompt is the task's text plus Locus's note to the model; "Repeat as a task" wants only the first. */
class RunNoteTest {
    @Test
    fun `the background note comes off a run's prompt, whatever the mode or trigger`() {
        val text = "Check my inbox\nfor anything urgent"
        assertEquals(text, ScheduledRun.withoutRunNote(prompt(text)))
        assertEquals(text, ScheduledRun.withoutRunNote(prompt(text, news = true)))
        assertEquals(text, ScheduledRun.withoutRunNote(prompt(text, fromEvent = true, news = true)))
        // A task already copied with the note before this fix carries it twice.
        assertEquals(text, ScheduledRun.withoutRunNote(prompt(prompt(text, news = true))))
    }

    @Test
    fun `text without the note comes back as it is`() {
        val typed = "  Summarise (briefly) "
        assertEquals(typed, ScheduledRun.withoutRunNote(typed))
        assertEquals("", ScheduledRun.withoutRunNote(""))
    }
}
