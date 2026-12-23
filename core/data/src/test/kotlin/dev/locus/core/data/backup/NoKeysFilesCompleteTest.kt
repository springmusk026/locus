package dev.locus.core.data.backup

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
import kotlin.test.assertFalse

/**
 * A backup without keys holds every agent-home file it planned, cleaned, or it fails with the file named (#855, #847):
 * a file that can't be read, or is gone or cut short once the plan began, never goes in as the uncleaned file.
 */
class NoKeysFilesCompleteTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = "sk-" + "Home9a8F3k2M9x1Lq7Wz4Rt6"
    private val home by lazy { tmp.newFolder("agent-home") }
    private val cleaning by lazy { BackupCleaning.create(emptyList(), tmp.newFolder("scratch")) }

    private val database by lazy {
        val bytes = ByteArray(4096)
        "SQLite format 3\u0000".encodeToByteArray().copyInto(bytes)
        bytes[63] = 8
        tmp.newFile("locus.db").apply { writeBytes(bytes) }
    }

    private fun note(path: String, text: String) = File(home, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun plan() = BackupArchive.plan(BackupSources(database, null, home, null, vault = null, cleaning = cleaning))

    private fun write(plan: BackupArchive.Plan): Map<String, String> {
        val manifest = BackupManifest(appVersion = "1", appVersionCode = 1, schemaVersion = 8, createdAt = 1, sections = plan.sections)
        val zip = ByteArrayOutputStream().also { BackupArchive.write(it, plan, manifest) }.toByteArray()
        return java.util.zip.ZipInputStream(ByteArrayInputStream(zip)).use { z -> generateSequence { z.nextEntry }.associate { it.name to z.readBytes().decodeToString() } }
    }

    @Test
    fun `an agent-home file that can't be read fails the backup, named`() {
        val file = note("memory/deploy.md", "token $key")
        assumeTrue(file.setReadable(false) && !file.canRead())
        try {
            val e = assertFailsWith<IOException> { plan() }
            assertContains(e.message!!, "agent-home/memory/deploy.md")
        } finally {
            file.setReadable(true)
        }
    }

    @Test
    fun `a file gone or cut short once the plan began fails, never the uncleaned file`() {
        val gone = note("memory/gone.md", "token $key")
        val item = BackupArchive.Item("agent-home/memory/gone.md", gone, gone.length())
        gone.delete()
        assertContains(assertFailsWith<BackupFilesChangedException> { cleaning.copy(item) { it } }.message!!, "agent-home/memory/gone.md")
        val short = note("memory/short.md", "token $key and more")
        val planned = BackupArchive.Item("agent-home/memory/short.md", short, short.length())
        short.writeText("token")
        assertContains(assertFailsWith<BackupFilesChangedException> { cleaning.copy(planned) { it } }.message!!, "agent-home/memory/short.md")
    }

    @Test
    fun `a file changed after the plan still goes in as the copy that was cleaned`() {
        val file = note("memory/deploy.md", "token $key")
        val plan = plan()
        file.writeText("now $key with more text after it")
        val out = write(plan)
        assertEquals("token [secret]", out.getValue("agent-home/memory/deploy.md"))
        out.values.forEach { assertFalse(key in it) }
    }
}
