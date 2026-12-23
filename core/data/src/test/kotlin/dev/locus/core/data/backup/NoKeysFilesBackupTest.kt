package dev.locus.core.data.backup

import dev.locus.core.agent.home.InstructionSeal
import dev.locus.core.agent.home.InstructionSet
import dev.locus.core.model.AppSettings
import dev.locus.core.model.IntegrityKey
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The files of a backup without keys (#847): agent-home's text files and `settings.json` go in as cleaned copies (JSON
 * still valid, times kept), binary files and the user's workspace files as they are, Locus's saved tool outputs cleaned,
 * the hashes of files as they were left out, and the phone's own files never written.
 */
class NoKeysFilesBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private val keys = (1..12).associateWith { "sk-" + "F" + (it + 10) + "a8F3k2M9x1Lq7Wz4Rt6Yb5" }
    private fun key(n: Int) = keys.getValue(n)
    private val time = 1_700_000_000_000L
    private val png = byteArrayOf(-119, 80, 78, 71, 0, 0, 0, 13) + key(12).encodeToByteArray()

    private fun write(root: File, path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text); setLastModified(time) }

    private fun home(): File = tmp.newFolder("agent-home").also { h ->
        write(h, "IDENTITY.md", "I am Locus. Key: ${key(1)}")
        write(h, "memory/MEMORY.md", "- deploy: uses ${key(2)}")
        write(h, "memory/deploy.md", "The token is ${key(3)}.")
        write(h, "memory/.undo.json", """[{"key":"u1","slug":"deploy","after":"${"ab".repeat(32)}"}]""")
        write(h, "projects/p1/memory/MEMORY.md", "- plain note")
        write(h, "projects/p1/memory/.undo.json", """[{"key":"u2","slug":"plain","after":"${"cd".repeat(32)}"}]""")
        write(h, "prompts.json", """{"prompts":[{"name":"Deploy","text":"Use \"${key(4)}\" here"}]}""")
        write(h, "skills/deploy/SKILL.md", "---\nname: deploy\ndescription: Deploys\n---\nRun with ${key(5)}")
        write(h, "skills/.seal", """{"items":{"deploy":"${"ef".repeat(32)}"},"mac":"m"}""")
        write(h, ".persona.seal", """{"items":{"IDENTITY.md":"${"01".repeat(32)}"},"mac":"m"}""")
        write(h, "history/memory/1-deploy.md", "Old: ${key(6)}")
        write(h, "skills-drafts/new/SKILL.md", "---\nname: new\ndescription: New\n---\n${key(7)}")
        File(h, "skills/deploy/logo.png").apply { writeBytes(png); setLastModified(time) }
    }

    private fun settings(): File = write(
        tmp.newFolder("datastore"), "settings.json",
        """{"providers":[{"id":"p","name":"Mine","format":"OPENAI_CHAT","baseUrl":"https://api.example.com/v1?key=${"Zx9" + "Plain7Key88q"}","model":"m"}],""" +
            """"customInstructions":"My key is ${key(8)}","customAgents":[{"id":"c","name":"Coder","command":"coder --token t0k3nv4lue99 --fast"}],"autoTitle":false}""",
    )

    private fun workspace(): File = tmp.newFolder("workspace").also { w ->
        write(w, "notes/mine.txt", "my own file with ${key(9)}")
        write(w, ".locus/out/20261101-142233-3fa-web_read.log", "fetched ${key(10)}")
        write(w, "projects/p1/.locus/out/20261101-142233-3fb-run.log", "ran with ${key(11)}")
    }

    private fun backUp(home: File, settings: File, workspace: File, cleaning: BackupCleaning?): Map<String, ByteArray> {
        val db = File(tmp.newFolder(), "locus.db").apply { writeBytes("SQLite format 3\u0000".encodeToByteArray() + ByteArray(84).also { it[47] = 1 }) }
        val plan = BackupArchive.plan(BackupSources(db, settings, home, workspace, vault = if (cleaning == null) mapOf("a" to "b") else null, cleaning = cleaning))
        val manifest = BackupManifest(appVersion = "0", appVersionCode = 1, schemaVersion = 1, createdAt = 0, sections = plan.sections)
        val zip = ByteArrayOutputStream().also { BackupArchive.write(it, plan, manifest) }.toByteArray()
        return java.util.zip.ZipInputStream(ByteArrayInputStream(zip)).use { z -> generateSequence { z.nextEntry }.filter { !it.isDirectory }.associate { it.name to (z.readBytes() to it.time) } }
            .mapValues { (name, v) -> v.first.also { if (name.startsWith("agent-home/memory/deploy")) assertEquals(time / 2000, v.second / 2000, "time of $name") } }
    }

    @Test
    fun `agent-home and settings go in cleaned, the workspace as it is but for Locus's saved outputs`() {
        val home = home()
        val settings = settings()
        val workspace = workspace()
        val before = (home.walkTopDown() + settings.parentFile.walkTopDown() + workspace.walkTopDown()).filter { it.isFile }.associateWith { it.readBytes() }
        val out = backUp(home, settings, workspace, BackupCleaning.create(emptyList(), tmp.newFolder("scratch")))
        // Nothing on the phone changed.
        before.forEach { (file, bytes) -> assertContentEquals(bytes, file.readBytes(), file.path) }
        (1..8).plus(10).plus(11).forEach { n -> out.forEach { (name, bytes) -> if (!name.endsWith(".png")) assertFalse(key(n) in bytes.decodeToString(), "${key(n)} in $name") } }
        assertTrue(key(9) in out.getValue("workspace/notes/mine.txt").decodeToString(), "the user's own workspace file is copied as it is")
        assertContentEquals(png, out.getValue("agent-home/skills/deploy/logo.png"), "a binary file is left alone")
        // JSON stays valid; the settings still load.
        Json.parseToJsonElement(out.getValue("agent-home/prompts.json").decodeToString())
        val restored = Json { ignoreUnknownKeys = true }.decodeFromString(AppSettings.serializer(), out.getValue("settings/settings.json").decodeToString())
        assertEquals("My key is [secret]", restored.customInstructions)
        assertFalse("Plain7Key88q" in restored.providers.single().baseUrl, restored.providers.single().baseUrl)
        assertTrue(restored.providers.single().baseUrl.startsWith("https://api.example.com/v1?key="))
        assertEquals("coder --token REMOVED --fast", restored.customAgents.single().command)
        assertFalse(restored.autoTitle)
        // Seals of the files as they were stay out; the undo fingerprint of a memory that changed is emptied, another kept.
        assertFalse("agent-home/skills/.seal" in out)
        assertFalse("agent-home/.persona.seal" in out)
        assertTrue("\"after\":\"\"" in out.getValue("agent-home/memory/.undo.json").decodeToString())
        assertTrue("cd".repeat(32) in out.getValue("agent-home/projects/p1/memory/.undo.json").decodeToString())
    }

    @Test
    fun `a backup with the keys copies every file byte for byte, seals included`() {
        val home = home()
        val settings = settings()
        val workspace = workspace()
        val out = backUp(home, settings, workspace, cleaning = null)
        home.walkTopDown().filter { it.isFile }.forEach { assertContentEquals(it.readBytes(), out.getValue("agent-home/" + it.relativeTo(home).path), it.path) }
        assertContentEquals(settings.readBytes(), out.getValue("settings/settings.json"))
        assertTrue(key(10) in out.getValue("workspace/.locus/out/20261101-142233-3fa-web_read.log").decodeToString())
    }

    @Test
    fun `a restore seals the cleaned skills and persona files with the phone's key, and trusts them`() {
        val out = backUp(home(), settings(), workspace(), BackupCleaning.create(emptyList(), tmp.newFolder("scratch")))
        val staged = tmp.newFolder("staged")
        out.filterKeys { it.startsWith("agent-home/") }.forEach { (name, bytes) -> File(staged, name.removePrefix("agent-home/")).apply { parentFile.mkdirs(); writeBytes(bytes) } }
        val key = object : IntegrityKey {
            private val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256")) }
            override fun mac(data: ByteArray): ByteArray = mac.doFinal(data)
            override fun createdThisRun() = false
        }
        val seal = InstructionSeal(key)
        seal.writeAll(staged)
        InstructionSet.entries.forEach { set -> assertEquals(emptyList(), seal.check(set, staged).changed, set.name) }
        assertTrue("[secret]" in File(staged, "skills/deploy/SKILL.md").readText())
    }
}
