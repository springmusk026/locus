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
 * Agent-home files are written whole or not at all (#744): a write that fails partway leaves the old version and no
 * temporary file. The failure is made by a folder standing where the temporary file goes, so writing it fails.
 */
class AtomicWriteTest {
    private val dir: File = Files.createTempDirectory("home").toFile()
    private val home = AgentHome(dir)

    @AfterTest
    fun cleanup() {
        dir.walkTopDown().forEach { it.setWritable(true) }
        dir.deleteRecursively()
    }

    /** Makes the next atomic write of [file] fail. */
    private fun blockWrite(file: File) {
        assertTrue(File(file.parentFile, ".${file.name}.tmp").mkdirs())
    }

    private fun assertNoTempFiles(folder: File) {
        assertEquals(emptyList(), folder.list().orEmpty().filter { it.endsWith(".tmp") })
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
