package dev.locus.core.data.agent

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When a saved helper report counts as being in its chat while Locus runs (#857). */
class HelperReportsTest {
    private val dir: File = Files.createTempDirectory("helper-reports").toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private val report = "<subagent_report agent=\"Researcher #1\" id=\"agent-1\" status=\"completed\">\nFinding: 42.\n</subagent_report>"

    private fun reports() = HelperReports(HelperReportFiles(dir)).also { it.keep(SavedHelperReport("agent-1", "chat", "completed", report, 10)) }

    private fun result(callId: String, content: String) = Message("t-$callId", "chat", Role.TOOL, listOf(Part.ToolResult(callId, "agent_wait", content)), 20)

    @Test
    fun `the call that handed a report out collects it, also when a long result lost that part in the middle`() {
        val r = reports()
        r.collected("w1", listOf("agent-1"))
        assertEquals("w1", HelperReportFiles(dir).load().single().collectedBy, "saved with the record")

        // Another call's result, and this call's answer without any report (recovery's "interrupted"), don't count.
        r.storedIn(result("w0", "<subagent_report agent=\"Researcher #2\" id=\"agent-2\" status=\"completed\">…"))
        r.storedIn(result("w1", "Interrupted: Locus was closed while this was running."))
        assertTrue(File(dir, "agent-1.json").isFile)

        // The long result: its start and end kept, this helper's part cut out.
        r.storedIn(result("w1", "<subagent_report agent=\"Researcher #2\" id=\"agent-2\" status=\"completed\">\n…[cut]…\n</subagent_report>"))
        assertFalse(File(dir, "agent-1.json").exists())
    }

    @Test
    fun `a stored result holding its tag collects it, from any call`() {
        val r = reports()
        r.storedIn(result("s9", report))
        assertFalse(File(dir, "agent-1.json").exists())
    }

    private fun left(name: String, age: Duration = Duration.ZERO) = File(dir, name).apply {
        writeText("{")
        setLastModified(System.currentTimeMillis() - age.inWholeMilliseconds)
    }

    @Test
    fun `a deleted chat's report takes its temporary and set-aside copies with it`() {
        reports()
        left("agent-1.json.tmp")
        left("agent-1.json.corrupt")
        val other = left("agent-2.json.corrupt")

        // A new process, which hasn't read the reports back yet.
        assertTrue(HelperReports(HelperReportFiles(dir)).forget(listOf("chat")))
        assertEquals(listOf(other), dir.listFiles().orEmpty().toList())
    }

    @Test
    fun `a copy that can't be deleted is said`() {
        val r = reports()
        // A folder with something in it, which File.delete refuses.
        File(dir, "agent-1.json.tmp/x").mkdirs()
        assertFalse(r.forget(listOf("chat")))
        assertFalse(File(dir, "agent-1.json").exists())
    }

    @Test
    fun `at start, copies no report leads to go once a week old, and a report set aside now keeps its week`() {
        reports()
        left("agent-2.json.tmp", 8.days)
        left("agent-3.json.corrupt", 8.days)
        left("agent-4.json.tmp", 6.days)
        left("agent-5.json.corrupt", 6.days)
        // Written long ago, and found broken by this start.
        left("agent-6.json", 30.days)

        val started = HelperReports(HelperReportFiles(dir))
        assertEquals(listOf("agent-1"), started.load().map { it.agentId })
        started.load()
        val kept = setOf("agent-1.json", "agent-4.json.tmp", "agent-5.json.corrupt", "agent-6.json.corrupt")
        assertEquals(kept, dir.list().orEmpty().toSet())
    }
}
