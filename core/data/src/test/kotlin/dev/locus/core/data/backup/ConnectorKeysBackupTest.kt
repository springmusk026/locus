package dev.locus.core.data.backup

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A key inside a connector's address stays out of a backup that leaves the vault out (#709). */
class ConnectorKeysBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `addresses lose their user and password, key-like query values and key-like path parts`() {
        assertEquals("https://mcp.example/mcp", ConnectorAddresses.scrub("https://me:hunter2@mcp.example/mcp"))
        assertEquals("https://mcp.example/mcp?api_key=REMOVED&region=eu", ConnectorAddresses.scrub("https://mcp.example/mcp?api_key=sk-abc123&region=eu"))
        assertEquals("https://mcp.example/mcp?token=REMOVED&key=REMOVED", ConnectorAddresses.scrub("https://mcp.example/mcp?token=t0k3n&key=k"))
        assertEquals("https://mcp.example/s/REMOVED/mcp", ConnectorAddresses.scrub("https://mcp.example/s/a1B2c3D4e5F6g7H8i9J0k/mcp"))
        // A 32-character key in lowercase hex, and a mixed-case 20-character one.
        assertEquals("https://mcp.example/s/REMOVED/mcp", ConnectorAddresses.scrub("https://mcp.example/s/0123456789abcdef0123456789abcdef/mcp"))
        assertEquals("https://mcp.example/k/REMOVED", ConnectorAddresses.scrub("https://mcp.example/k/aB3dE6gH9jK2mN5pQ8sT"))
        // Ordinary addresses are left as they are: a UUID, a lowercase project id, a long plain word.
        listOf(
            "https://mcp.example/projects/123e4567-e89b-12d3-a456-426614174000/mcp",
            "https://mcp.example/p/myproject2026staging/mcp",
            "https://mcp.example/integrations-for-notifications/mcp",
            "https://api.githubcopilot.com/mcp/", "https://mcp.example:8443/v1/sse?region=eu#top", "http://192.168.1.5:8080/mcp", "not a url",
        ).forEach {
            assertEquals(it, ConnectorAddresses.scrub(it))
        }
    }

    @Test
    fun `a backup without the vault keeps connectors but not the keys in their addresses`() {
        val home = tmp.newFolder("agent-home")
        val secret = """{"id":"zap","kind":"mcp","name":"Zap","baseUrl":"https://me:pw@mcp.example/s/a1B2c3D4e5F6g7H8i9J0k/mcp?api_key=sk-live-1","createdBy":"user"}"""
        val plain = """{"id":"gh","kind":"mcp","name":"GitHub","baseUrl":"https://api.githubcopilot.com/mcp/"}"""
        File(home, "connectors").mkdirs()
        File(home, "connectors/zap.json").writeText(secret)
        File(home, "connectors/gh.json").writeText(plain)
        File(home, "connectors-drafts").mkdirs()
        File(home, "connectors-drafts/zap.json").writeText(secret)
        File(home, "history/connectors").mkdirs()
        File(home, "history/connectors/1-zap.json").writeText(secret)
        File(home, "memory").mkdirs()
        File(home, "memory/notes.json").writeText(secret)

        val without = entries(home, vault = null)
        listOf("agent-home/connectors/zap.json", "agent-home/connectors-drafts/zap.json", "agent-home/history/connectors/1-zap.json").forEach { name ->
            val text = without.getValue(name)
            assertTrue("\"name\":\"Zap\"" in text, name)
            listOf("pw@", "a1B2c3D4e5F6g7H8i9J0k", "sk-live-1").forEach { assertFalse(it in text, "$it in $name") }
            assertTrue("https://mcp.example/s/REMOVED/mcp?api_key=REMOVED" in text, name)
        }
        assertEquals(plain, without.getValue("agent-home/connectors/gh.json"))
        // Only connector files: other agent-home files are copied as they are.
        assertEquals(secret, without.getValue("agent-home/memory/notes.json"))
        // The phone's own file is untouched.
        assertEquals(secret, File(home, "connectors/zap.json").readText())

        // With the vault included the user chose to carry keys: the addresses go in whole.
        assertEquals(secret, entries(home, vault = mapOf("a" to "b")).getValue("agent-home/connectors/zap.json"))
    }

    @Test
    fun `a temporary file a write cut short left in agent-home isn't backed up`() {
        val home = tmp.newFolder("agent-home")
        val secret = """{"id":"zap","kind":"mcp","name":"Zap","baseUrl":"https://mcp.example/s/a1B2c3D4e5F6g7H8i9J0k/mcp?api_key=sk-live-1"}"""
        File(home, "connectors").mkdirs()
        // What a connector save that died before its rename leaves: the scrubbing reads only .json files.
        File(home, "connectors/.locus-8123456789.tmp").writeText(secret)
        File(home, "memory").mkdirs()
        File(home, "memory/.coffee.md.tmp").writeText("half a note")
        File(home, "memory/coffee.md").writeText("Flat white.")

        // A skill's own file isn't one, whatever its folder is called.
        File(home, "skills/weekly/memory").mkdirs()
        File(home, "skills/weekly/memory/.notes.tmp").writeText("the skill's own")

        val names = entries(home, vault = null).keys
        assertEquals(setOf("agent-home/memory/coffee.md", "agent-home/skills/weekly/memory/.notes.tmp"), names.filter { it.startsWith("agent-home/") }.toSet())
        assertTrue(names.none { "sk-live-1" in it || "/.locus-" in it }, names.toString())
        assertFalse(entries(home, vault = null).values.any { "sk-live-1" in it })
    }

    private fun entries(home: File, vault: Map<String, String>?): Map<String, String> {
        val snapshot = File(tmp.newFolder(), "locus.db").apply { writeBytes(ByteArray(100)) }
        val plan = BackupArchive.plan(BackupSources(snapshot, settingsFile = null, agentHome = home, workspace = null, vault = vault))
        val manifest = BackupManifest(appVersion = "0", appVersionCode = 1, schemaVersion = 1, createdAt = 0, sections = plan.sections)
        val out = ByteArrayOutputStream()
        BackupArchive.write(out, plan, manifest)
        return ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.filterNot { it.isDirectory }.associate { it.name to zip.readBytes().decodeToString() }
        }
    }
}
