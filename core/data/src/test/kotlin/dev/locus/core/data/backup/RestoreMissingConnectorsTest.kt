package dev.locus.core.data.backup

import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which restored connectors something was left out of (#833), recorded for the restore notice the way a failed
 * reschedule is: only once the restore is final, kept across process deaths until dismissed, never for a restore
 * that was rolled back or that left nothing out, and replaced by the next restore.
 */
class RestoreMissingConnectorsTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Phone(val root: File, val fs: RestoreFs = RestoreFs()) {
        val db = File(root, "databases/locus.db")
        val agentHome = File(root, "files/agent-home")

        fun restore(fs: RestoreFs = this.fs) = PendingRestore(
            File(root, "no_backup/restore"), db, File(root, "files/datastore/settings.json"), agentHome,
            File(root, "files/workspace"), File(root, "files/datastore/secrets.enc"), fs = fs,
        )
    }

    private fun connector(id: String, name: String, command: String, baseUrl: String = "") =
        """{"id":"$id","kind":"mcp","name":"$name","description":"d","baseUrl":"$baseUrl",""" +
            (if (command.isEmpty()) "" else """"local":{"command":"$command","args":["--port","8080"]},""") + """"createdBy":"user"}"""

    /** Stages a backup's agent-home with [files] (name to JSON) under `connectors/`, plus a draft that never counts. */
    private fun stage(restore: PendingRestore, files: Map<String, String>, database: Boolean = false, held: Map<String, String> = emptyMap()) {
        val dir = File(restore.staged, "agent-home/connectors").apply { mkdirs() }
        files.forEach { (name, text) -> File(dir, name).writeText(text) }
        File(restore.staged, "agent-home/connectors-drafts").mkdirs()
        File(restore.staged, "agent-home/connectors-drafts/d.json").writeText(connector("d", "Draft", "npx srv --token REMOVED"))
        held.forEach { (id, text) -> File(restore.staged, "agent-home/connectors-drafts/$id.json").writeText(text) }
        if (database) File(restore.staged, BackupArchive.DATABASE_ENTRY).apply { parentFile.mkdirs(); writeText("backup db") }
        restore.noteMissingConnectors(held.keys)
        restore.markReady()
    }

    private val missing = mapOf(
        "brave.json" to connector("brave", "Brave", "npx srv --api-key REMOVED"),
        "zap.json" to connector("zap", "Zap", "", baseUrl = "https://mcp.example/s/REMOVED/mcp"),
        "fetch.json" to connector("fetch", "Fetch", "uvx mcp-server-fetch"),
        // An older backup's own marker, in an argument.
        "old.json" to """{"id":"old","kind":"mcp","name":"Old","description":"d","local":{"command":"npx srv","args":["--token","REMOVED"]}}""",
    )

    @Test
    fun `a finished restore names its connectors with something left out, until dismissed, across process deaths`() {
        val phone = Phone(tmp.newFolder())
        val restore = phone.restore()
        stage(restore, missing)
        assertNull(restore.missingConnectors(), "nothing to say before the restore is in place")
        assertTrue(restore.apply())
        assertEquals(listOf("Brave", "Old", "Zap"), restore.missingConnectors())
        // A new process reads the same record.
        assertEquals(listOf("Brave", "Old", "Zap"), phone.restore().missingConnectors())
        phone.restore().clearMissingConnectors()
        assertNull(restore.missingConnectors())
        assertNull(phone.restore().missingConnectors())
    }

    @Test
    fun `a notice dismissed after a cleanup that was cut short doesn't come back`() {
        val phone = Phone(tmp.newFolder())
        val cutShort = object : RestoreFs() {
            override fun delete(file: File) = if (file.name == "restore") throw java.io.IOException("stopped") else super.delete(file)
        }
        val restore = phone.restore(cutShort)
        stage(restore, missing)
        restore.apply()
        assertEquals(listOf("Brave", "Old", "Zap"), restore.missingConnectors(), "said though the cleanup stopped")
        restore.clearMissingConnectors()
        // The next start finishes the cleanup.
        val next = phone.restore()
        next.apply()
        assertFalse(next.root.exists(), "the cleanup is finished")
        assertNull(next.missingConnectors())
    }

    /** A finished restore that left Brave incomplete, so a later one's record can be told from it. */
    private fun earlierRestore(phone: Phone) {
        val earlier = phone.restore()
        stage(earlier, mapOf("brave.json" to missing.getValue("brave.json"), "fetch.json" to missing.getValue("fetch.json")))
        assertTrue(earlier.apply())
        assertEquals(listOf("Brave"), earlier.missingConnectors())
    }

    @Test
    fun `nothing is said when nothing was left out`() {
        val phone = Phone(tmp.newFolder())
        earlierRestore(phone)
        val restore = phone.restore()
        stage(restore, mapOf("fetch.json" to connector("fetch", "Fetch", "uvx mcp-server-fetch")))
        assertTrue(restore.apply())
        assertNull(restore.missingConnectors())
    }

    @Test
    fun `a restore that was rolled back says nothing of its own`() {
        val failing = object : RestoreFs() {
            override fun rename(from: File, to: File) {
                if (from.name == "agent-home" && from.parentFile?.name == "staged") throw IOException("injected")
                super.rename(from, to)
            }

            override fun copy(from: File, to: File) = throw IOException("injected")
        }
        val phone = Phone(tmp.newFolder())
        earlierRestore(phone)
        val restore = phone.restore(failing)
        stage(restore, missing)
        assertFalse(restore.apply())
        // The data in place is the earlier restore's, and so is the record.
        assertEquals(listOf("Brave"), restore.missingConnectors())
    }

    @Test
    fun `a restored database that never opens is rolled back without a word about its connectors`() = runTest {
        val phone = Phone(tmp.newFolder())
        earlierRestore(phone)
        phone.db.apply { parentFile.mkdirs(); writeText("old db") }
        val restore = phone.restore()
        stage(restore, missing, database = true)
        assertTrue(restore.apply())
        assertEquals(listOf("Brave"), restore.missingConnectors(), "not final until Room has opened the restored database")
        assertFalse(restore.confirmDatabase(pause = {}) { error("can't open") })
        assertFalse(phone.restore().apply())
        assertEquals("old db", phone.db.readText())
        assertEquals(listOf("Brave"), phone.restore().missingConnectors())
    }

    @Test
    fun `a restored database that opens makes the record final`() = runTest {
        val phone = Phone(tmp.newFolder())
        phone.db.apply { parentFile.mkdirs(); writeText("old db") }
        val restore = phone.restore()
        stage(restore, missing, database = true)
        assertTrue(restore.apply())
        assertTrue(restore.confirmDatabase(pause = {}) { })
        assertEquals(listOf("Brave", "Old", "Zap"), restore.missingConnectors())
    }

    @Test
    fun `the next restore replaces the record`() {
        val phone = Phone(tmp.newFolder())
        val first = phone.restore()
        stage(first, missing)
        assertTrue(first.apply())
        assertEquals(listOf("Brave", "Old", "Zap"), first.missingConnectors())

        val second = phone.restore()
        stage(second, mapOf("fetch.json" to connector("fetch", "Fetch", "uvx mcp-server-fetch")))
        assertTrue(second.apply())
        assertNull(second.missingConnectors())

        val third = phone.restore()
        stage(third, mapOf("brave.json" to missing.getValue("brave.json")))
        assertTrue(third.apply())
        assertEquals(listOf("Brave"), third.missingConnectors())
    }

    @Test
    fun `connectors that only wait for a review are named apart from those with something left out`() {
        val phone = Phone(tmp.newFolder())
        val restore = phone.restore()
        val held = mapOf("files" to connector("files", "My\\n\\nfiles", "files-server"), "zip" to connector("zip", "Zip", "zip --key REMOVED"))
        stage(restore, mapOf("brave.json" to missing.getValue("brave.json")), held = held)
        assertTrue(restore.apply())
        assertEquals(listOf("Brave", "Zip") to listOf("My files"), restore.missingConnectors() to restore.waitingConnectors())
        phone.restore().clearMissingConnectors()
        assertEquals(null to null, restore.missingConnectors() to restore.waitingConnectors())

        val second = phone.restore()
        stage(second, emptyMap(), held = held - "zip")
        assertTrue(second.apply())
        assertEquals(null to listOf("My files"), second.missingConnectors() to second.waitingConnectors())
        // The record of an earlier version of Locus, read after an update.
        second.missingFile.writeText("Br\u202Eave\u2028Search\n\u200B\nZip")
        assertEquals(listOf("Brave Search", "Zip") to null, second.missingConnectors() to second.waitingConnectors())
    }
}
