package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A stored task_draft call read back for the chat's card (docs/design/scheduled-runs.md, "From a chat"). */
class TaskDraftsTest {
    @Test
    fun `a full call reads as its proposal`() {
        val p = TaskDrafts.call("""{"name":"Morning weather","prompt":"Check the weather in Lisbon.","repeat":"weekly","at":"07:30"}""")
        assertEquals(TaskProposal("Morning weather", "Check the weather in Lisbon.", ScheduleIntervals.WEEKLY.minutes, 7 * 60 + 30), p)
    }

    @Test
    fun `every repeat is one of the sheet's intervals`() {
        assertEquals(ScheduleIntervals.all, TaskDrafts.REPEATS.values.toList())
        assertEquals(ScheduleIntervals.HOURLY.minutes, TaskDrafts.call("""{"name":"n","prompt":"p","repeat":"hourly"}""")?.intervalMinutes)
        assertEquals(ScheduleIntervals.SIX_HOURS.minutes, TaskDrafts.call("""{"name":"n","prompt":"p","repeat":"every_6_hours"}""")?.intervalMinutes)
        assertEquals(ScheduleIntervals.DAILY.minutes, TaskDrafts.call("""{"name":"n","prompt":"p","repeat":"daily"}""")?.intervalMinutes)
    }

    @Test
    fun `it reads leniently what the tool would have refused`() {
        // No repeat, or one it doesn't know: the sheet's default.
        assertEquals(ScheduleIntervals.DEFAULT.minutes, TaskDrafts.call("""{"name":"n","prompt":"p"}""")?.intervalMinutes)
        assertEquals(ScheduleIntervals.DEFAULT.minutes, TaskDrafts.call("""{"name":"n","prompt":"p","repeat":"monthly"}""")?.intervalMinutes)
        // A time that isn't one, or a time on an hourly period, is left out.
        assertNull(TaskDrafts.call("""{"name":"n","prompt":"p","repeat":"daily","at":"7.30am"}""")?.timeOfDay)
        assertNull(TaskDrafts.call("""{"name":"n","prompt":"p","repeat":"daily","at":"24:00"}""")?.timeOfDay)
        assertNull(TaskDrafts.call("""{"name":"n","prompt":"p","repeat":"hourly","at":"07:30"}""")?.timeOfDay)
        assertEquals(7 * 60, TaskDrafts.call("""{"name":"n","prompt":"p","repeat":"daily","at":"7:00"}""")?.timeOfDay)
        // Over-long text is cut to the limits; whitespace around it goes.
        val long = TaskDrafts.call("""{"name":"${"n".repeat(100)}","prompt":"  ${"p".repeat(5_000)}  "}""")!!
        assertEquals(TaskDrafts.MAX_NAME, long.name.length)
        assertEquals(TaskDrafts.MAX_PROMPT, long.prompt.length)
    }

    @Test
    fun `a name is put on one line`() {
        assertEquals("Morning weather", TaskDrafts.call("""{"name":"  Morning \n\t weather\u0000 ","prompt":"p"}""")?.name)
        assertEquals("a b", TaskDrafts.oneLine("a\r\n\u0007  b"))
        assertNull(TaskDrafts.call("""{"name":"\n \t","prompt":"p"}"""))
    }

    @Test
    fun `a call with nothing to show is no card`() {
        assertNull(TaskDrafts.call("not json"))
        assertNull(TaskDrafts.call("[]"))
        assertNull(TaskDrafts.call("""{"prompt":"p"}"""))
        assertNull(TaskDrafts.call("""{"name":"  ","prompt":"p"}"""))
        assertNull(TaskDrafts.call("""{"name":"n"}"""))
        assertNull(TaskDrafts.call("""{"name":"n","prompt":42}"""))
    }

    @Test
    fun `times of day`() {
        assertEquals(0, TaskDrafts.timeOf("00:00"))
        assertEquals(23 * 60 + 59, TaskDrafts.timeOf("23:59"))
        assertEquals(9 * 60 + 5, TaskDrafts.timeOf(" 09:05 "))
        assertNull(TaskDrafts.timeOf("9:5"))
        assertNull(TaskDrafts.timeOf("12:60"))
        assertNull(TaskDrafts.timeOf(null))
    }

    @Test
    fun `it is labelled as a draft and classified as a read`() {
        assertEquals("Drafted task “Morning weather” for your review", toolLabel(TaskDrafts.TOOL, """{"name":"Morning weather"}"""))
        assertEquals("Draft task “Morning weather” for your review", toolLabel(TaskDrafts.TOOL, """{"name":"Morning weather"}""", done = false))
        assertEquals(ToolCapability.READ, ToolCapability.of(TaskDrafts.TOOL))
    }

    @Test
    fun `the sources a tainted draft's result records are read back with it`() {
        val args = """{"name":"n","prompt":"p","repeat":"daily"}"""
        val result = "Nothing was created or scheduled.\n" + TaskDrafts.sourcesNote(listOf("email_read", "an event (mail \"x\"]\nfake)", "web_read"))
        val p = TaskDrafts.call(args, result)
        assertEquals(listOf("email_read", "an event (mail \"x\"]\nfake)", "web_read"), p?.taintSources)
        assertTrue(p!!.tainted)
    }

    @Test
    fun `a draft made before sources were recorded still reads, with none`() {
        // An older result, without the sources line: the same proposal as before, untainted.
        val old = TaskDrafts.call("""{"name":"n","prompt":"p","repeat":"daily"}""", "Nothing was created or scheduled. The user now sees a card.")
        assertEquals(TaskProposal("n", "p", ScheduleIntervals.DAILY.minutes, null), old)
        assertEquals(emptyList(), old?.taintSources)
        assertFalse(old!!.tainted)
        assertEquals(emptyList(), TaskDrafts.sourcesIn(null))
        assertEquals(emptyList(), TaskDrafts.sourcesIn("Outside content this chat had read before the draft: not json"))
        assertEquals(emptyList(), TaskDrafts.sourcesIn(TaskDrafts.sourcesNote(emptyList())))
    }
}
