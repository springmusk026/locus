package dev.locus.core.data.backup

import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A backup holds every file it planned, or it fails (#855): nothing is left out without saying so. */
class BackupCompleteTest {
    @get:Rule val tmp = TemporaryFolder()

    private val workspace by lazy { tmp.newFolder("workspace") }

    private val database by lazy {
        val bytes = ByteArray(4096)
        "SQLite format 3\u0000".encodeToByteArray().copyInto(bytes)
        bytes[63] = 8
        tmp.newFile("locus.db").apply { writeBytes(bytes) }
    }

    private fun plan() = BackupArchive.plan(BackupSources(database, settingsFile = null, agentHome = tmp.root.resolve("home").apply { mkdirs() }, workspace = workspace, vault = null))

    private fun write(plan: BackupArchive.Plan): ByteArray {
        val manifest = BackupManifest(appVersion = "1", appVersionCode = 1, schemaVersion = 8, createdAt = 1, sections = plan.sections)
        return ByteArrayOutputStream().also { BackupArchive.write(it, plan, manifest) }.toByteArray()
    }

    private fun restore(bytes: ByteArray): File =
        BackupArchive.extract(ByteArrayInputStream(bytes), tmp.newFolder(), maxSchema = 8, checkDatabase = { emptyList() }).let { it.staged.resolve(BackupArchive.WORKSPACE) }

    @Test fun `a file moved after the plan fails the backup instead of becoming an empty one`() {
        val file = File(workspace, "today.txt").apply { writeText("text") }
        val plan = plan()
        assertTrue(file.renameTo(File(workspace, "tomorrow.txt")))
        val e = assertFailsWith<BackupFilesChangedException> { write(plan) }
        assertContains(e.message!!, "workspace/today.txt")
        assertEquals("text", restore(write(plan())).resolve("tomorrow.txt").readText())
    }

    @Test fun `a file deleted or cut short after the plan fails the backup`() {
        val file = File(workspace, "notes.txt").apply { writeText("a whole file") }
        val whole = plan()
        file.writeText("a wh")
        assertFailsWith<BackupFilesChangedException> { write(whole) }
        val short = plan()
        assertTrue(file.delete())
        assertFailsWith<BackupFilesChangedException> { write(short) }
    }

    @Test fun `a folder that can't be read fails the backup and is named, an empty one is kept`() {
        File(workspace, "empty").mkdirs()
        assertTrue(restore(write(plan())).resolve("empty").isDirectory)
        val closed = File(workspace, "closed").apply { mkdirs() }
        File(closed, "inside.txt").writeText("text")
        assumeTrue(closed.setReadable(false) && closed.listFiles() == null)
        try {
            val e = assertFailsWith<IOException> { plan() }
            assertContains(e.message!!, "workspace/closed")
            // The size shown before a backup is still an estimate, not an error.
            assertEquals(0, BackupArchive.sizeOf(workspace))
        } finally {
            closed.setReadable(true)
        }
        assertEquals("text", restore(write(plan())).resolve("closed/inside.txt").readText())
    }

    @Test fun `a folder whose files can't be opened fails the backup too`() {
        val closed = File(workspace, "closed").apply { mkdirs() }
        File(closed, "inside.txt").writeText("text")
        assumeTrue(closed.setExecutable(false) && closed.listFiles()?.size == 1 && !File(closed, "inside.txt").exists())
        try {
            assertContains(assertFailsWith<IOException> { plan() }.message!!, "workspace/closed/inside.txt")
        } finally {
            closed.setExecutable(true)
        }
    }

    @Test fun `a name a restore refuses fails the backup, not the restore`() {
        val odd = File(workspace, "a\\b.txt").apply { writeText("text") }
        assertContains(assertFailsWith<IOException> { plan() }.message!!, "workspace/a\\b.txt")
        // The size shown before a backup still counts it, without an error.
        assertEquals(4, BackupArchive.sizeOf(workspace))
        assertTrue(odd.delete())
        restore(write(plan()))
    }

    @Test fun `files may grow as much as a restore accepts, and not one byte more`() {
        val log = File(workspace, "log.txt").apply { writeText("log") }
        val plan = plan()
        val room = BackupArchive.sizeCap(plan.totalBytes) - plan.totalBytes
        log.appendBytes(ByteArray(room.toInt()))
        assertEquals(3 + room, restore(write(plan)).resolve("log.txt").length())
        log.appendBytes(ByteArray(1))
        assertFailsWith<BackupFilesChangedException> { write(plan) }
    }

    @Test fun `changed files are tried again a few times, any other failure isn't`() = runTest {
        var tries = 0
        assertEquals("whole", retryChangedFiles { if (++tries < CHANGED_FILES_ATTEMPTS) throw BackupFilesChangedException("moved") else "whole" })
        assertEquals(CHANGED_FILES_ATTEMPTS, tries)
        tries = 0
        assertFailsWith<BackupFilesChangedException> { retryChangedFiles { tries++; throw BackupFilesChangedException("moved") } }
        assertEquals(CHANGED_FILES_ATTEMPTS, tries)
        tries = 0
        assertFailsWith<IOException> { retryChangedFiles { tries++; throw IOException("disk full") } }
        assertEquals(1, tries)
    }
}
