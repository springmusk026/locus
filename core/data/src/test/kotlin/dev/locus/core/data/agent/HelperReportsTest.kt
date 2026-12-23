package dev.locus.core.data.agent

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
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
}
