package dev.locus.core.data.agent

import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A read that fails says nothing about the file: a good one is never set aside for it, only one whose content is broken. */
class SavedFilesTest {
    private val dir: File = Files.createTempDirectory("saved").toFile()
    private val reports = mutableListOf<String>()

    @After
    fun cleanUp() {
        dir.listFiles().orEmpty().forEach { it.setReadable(true) }
        dir.deleteRecursively()
    }

    @Test
    fun `a read that fails for an instant is tried again`() {
        val file = File(dir, "a.json").apply { writeText("[]") }
        var tries = 0
        assertEquals("[]", readSavedFile(file) { if (++tries < 3) throw FileNotFoundException("No such file or directory") else it.readText() })
        assertEquals(3, tries)
    }

    @Test
    fun `a file that stays unreadable is an error, a missing one is not`() {
        val file = File(dir, "a.json").apply { writeText("[]") }
        assertFailsWith<IOException> { readSavedFile(file) { throw IOException("I/O error") } }
        assertTrue(file.exists())
        assertNull(readSavedFile(File(dir, "none.json")))
    }

    @Test
    fun `a file removed while it is read is a missing one`() {
        val file = File(dir, "a.json").apply { writeText("[]") }
        assertNull(readSavedFile(file) { it.delete(); throw FileNotFoundException("No such file or directory") })
    }

    @Test
    fun `a queue that can't be read now stays in place, is never written over, and comes back`() {
        MessageQueue(dir).add("chat", "saved")
        val file = File(dir, "chat.json").apply { setReadable(false) }
        // Root reads anything.
        assumeFalse(file.canRead())

        val q = MessageQueue(dir, report = { _, details -> reports += details })
        assertTrue(q.load().isEmpty())
        q.add("chat", "new")
        assertTrue(file.exists())
        assertFalse(File(dir, "chat.json.corrupt").exists())
        assertTrue(reports.isNotEmpty() && reports.all { "left in place" in it }, "$reports")

        file.setReadable(true)
        q.add("chat", "newer")
        assertEquals(listOf("saved", "new", "newer"), q.get("chat").map { it.text })
        assertEquals(listOf("saved", "new", "newer"), MessageQueue(dir).also { it.load() }.get("chat").map { it.text })
    }

    @Test
    fun `a helper's report that can't be read now stays in place`() {
        val record = SavedHelperReport("helper", "chat", "done", "report", 1)
        HelperReportFiles(dir).write(record)
        val file = File(dir, "helper.json").apply { setReadable(false) }
        assumeFalse(file.canRead())

        val files = HelperReportFiles(dir) { _, details -> reports += details }
        assertTrue(files.load().isEmpty())
        assertFalse(File(dir, "helper.json.corrupt").exists())
        file.setReadable(true)
        assertEquals(listOf(record), files.load())
    }
}
