package dev.locus.core.agent.home

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Agent-home files are written whole or not at all (#744): a write that fails leaves the old version and no temporary
 * file. Saves through [AgentHome] are made to fail by a folder that can't take a new file (a plain overwrite of the
 * existing file would still go through there); the helper's own clean-up by a rename that can't replace the target.
 */
class AtomicWriteTest {
    private val dir: File = Files.createTempDirectory("home").toFile()
    private val home = AgentHome(dir)

    @AfterTest
    fun cleanup() {
        dir.walkTopDown().forEach { it.setWritable(true) }
        dir.deleteRecursively()
    }

    /** Makes the next atomic write of [file] fail: its folder can't take a new file, though [file] itself stays writable. */
    private fun blockWrite(file: File) {
        assertTrue(file.canWrite())
        assertTrue(file.parentFile.setWritable(false))
    }

    private fun assertNoTempFiles(folder: File) {
        assertEquals(emptyList(), folder.list().orEmpty().filter { it.endsWith(".tmp") })
    }

    @Test
    fun `a write whose rename fails removes its temporary file and leaves the target`() {
        // A folder with something in it can't be replaced by a file.
        val target = File(dir, "notes.md").apply { mkdirs() }
        File(target, "inside.txt").writeText("kept")
        assertFails { writeAtomically(target, "new") }
        assertEquals("kept", File(target, "inside.txt").readText())
        assertNoTempFiles(dir)
    }

    @Test
    fun `writers of the same file at once each use their own temporary file`() {
        val target = File(home.connectorsDir, "todo.json")
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val texts = (0 until 8).map { t -> "writer $t ".repeat(2_000) }
        val threads = texts.map { text ->
            Thread { repeat(50) { runCatching { writeAtomically(target, text) }.onFailure { failures += it } } }
        }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        assertEquals(emptyList(), failures.toList())
        assertTrue(target.readText() in texts, "the file is one writer's whole text")
        assertNoTempFiles(home.connectorsDir)
    }

    @Test
    fun `a file whose name is near the limit can still be written`() {
        // 253 bytes: the name fits (255 at most), a temporary name derived from it wouldn't.
        val target = File(dir, "n".repeat(248) + ".json")
        writeAtomically(target, "{}")
        assertEquals("{}", target.readText())
        assertNoTempFiles(dir)
    }

    @Test
    fun `temporary files a process left when it died are swept at the next start`() {
        val old = System.currentTimeMillis() - 60_000
        fun leftover(path: String) = File(dir, path).apply { parentFile.mkdirs(); writeText("x"); setLastModified(old) }
        val connector = leftover("connectors/.locus-8123456789.tmp")
        val skill = leftover("skills/weekly/.locus-1.tmp")
        val note = leftover("memory/.coffee.md.tmp")
        val projectNote = leftover("projects/0b6a4f1e-2c3d-4e5f-8a9b-0c1d2e3f4a5b/memory/.MEMORY.md.tmp")
        // Not leftovers: history keeps what it copied, a skill's own dotted file isn't a temp, and one being written now stays.
        val history = leftover("history/connectors/.locus-2.tmp")
        val skillFile = leftover("skills/weekly/.notes.tmp")
        val skillMemory = leftover("skills/weekly/assets/memory/.notes.tmp")
        val skillNamed = leftover("skills/weekly/.locus-notes.tmp")
        val now = File(dir, "connectors/.locus-3.tmp").apply { writeText("x"); setLastModified(System.currentTimeMillis() + 60_000) }

        AgentHome(dir)

        listOf(connector, skill, note, projectNote).forEach { assertFalse(it.exists(), it.path) }
        listOf(history, skillFile, skillMemory, skillNamed, now).forEach { assertTrue(it.exists(), it.path) }
    }

    private fun connector(description: String) = Connector(
        id = "todo", name = "Todo", description = description, baseUrl = "https://api.todo.test",
        operations = listOf(Connector.Operation("list", "List", "GET", "/v1/items")),
    )

    @Test
    fun `a connector whose save fails keeps the old version`() {
        home.addConnector(connector("old"))
        blockWrite(File(home.connectorsDir, "todo.json"))
        assertFails { home.addConnector(connector("new")) }
        assertEquals("old", home.connector("todo")?.description)
        assertNoTempFiles(home.connectorsDir)
    }

    @Test
    fun `a persona file whose save fails keeps the old version`() {
        home.writePersona(AgentHome.PersonaFile.USER, "Old text")
        blockWrite(File(dir, "USER.md"))
        assertFails { home.writePersona(AgentHome.PersonaFile.USER, "New text") }
        assertEquals("Old text", home.readPersona(AgentHome.PersonaFile.USER))
        assertNoTempFiles(dir)
    }

    @Test
    fun `project instructions whose save fails keep the old version`() {
        val id = "0b6a4f1e-2c3d-4e5f-8a9b-0c1d2e3f4a5b"
        home.writeProjectInstructions(id, "Old rules")
        blockWrite(File(home.projectDir(id), "AGENTS.md"))
        assertFails { home.writeProjectInstructions(id, "New rules") }
        assertEquals("Old rules", home.projectInstructions(id))
        assertNoTempFiles(home.projectDir(id))
    }

    @Test
    fun `a helper draft never has its AGENT_md without its outside-content mark`() {
        // A folder where the mark goes, which the draft's clean-up can't remove (it holds a file it may not delete),
        // makes writing the mark fail.
        val draft = File(home.agentDraftsDir, "reader")
        val mark = File(draft, AgentDraftTaint.FILE)
        File(mark, "stuck").apply { parentFile.mkdirs() }.writeText("x")
        assertTrue(mark.setWritable(false))
        val definition = AgentHome.AgentDefinition("reader", "Reads pages", listOf("web_search"), body = "Read.", taintSources = listOf("web_fetch"))
        assertFails { home.draftAgent(definition) }
        assertFalse(File(draft, "AGENT.md").exists(), "AGENT.md was written before the mark")
    }
}
