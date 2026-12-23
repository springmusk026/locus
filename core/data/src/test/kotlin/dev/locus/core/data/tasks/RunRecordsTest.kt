package dev.locus.core.data.tasks

import dev.locus.core.model.TaskRunOutcome
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** [RunRecords]: a run's two stages by work id, kept for a month, and never an exception. */
class RunRecordsTest {
    @get:Rule val folder = TemporaryFolder()

    private val done = RunReport(TaskRunOutcome.DONE, "Dry all week.", noNews = true, conversationId = "c1")

    @Test
    fun `a sent record has its chat and no end, until the end is written`() {
        val records = RunRecords(folder.newFolder("r"))
        records.sent("w1", "c1")
        assertNull(records.read("w1"))
        assertEquals("c1", records.sentChat("w1"))

        records.write("w1", done)
        assertEquals(done, records.read("w1"))
        assertEquals("c1", records.sentChat("w1"))

        records.clear("w1")
        assertNull(records.read("w1"))
        assertNull(records.sentChat("w1"))
    }

    @Test
    fun `a record from before the stages reads as ended`() {
        val dir = folder.newFolder("r")
        File(dir, "w1.json").writeText("""{"outcome":"DONE","summary":"Dry all week.","noNews":true,"chat":"c1"}""")
        assertEquals(done, RunRecords(dir).read("w1"))
    }

    @Test
    fun `a record is kept for 30 days, then pruned on a write`() {
        val dir = folder.newFolder("r")
        var now = 1_000_000_000_000L
        val records = RunRecords(dir) { now }
        records.write("old", done)
        File(dir, "old.json").setLastModified(now)

        // A phone off for three weeks still finds it.
        now += 21 * DAY
        records.write("other", done)
        assertEquals(done, records.read("old"))

        now += 10 * DAY
        records.sent("newer", "c2")
        assertNull(records.read("old"))
        assertEquals("c2", records.sentChat("newer"))
    }

    @Test
    fun `nothing it does throws, whatever the disk`() {
        val notADir = folder.newFile("records")
        val records = RunRecords(notADir)
        records.sent("w1", "c1")
        records.write("w1", done)
        records.clear("w1")
        assertNull(records.read("w1"))
        assertNull(records.sentChat("w1"))
    }

    private companion object {
        const val DAY = 24 * 60 * 60 * 1000L
    }
}
