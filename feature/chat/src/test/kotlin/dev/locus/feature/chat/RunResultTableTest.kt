package dev.locus.feature.chat

import dev.locus.core.agent.TaskReceipts
import dev.locus.core.data.acp.AcpLocation
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentTurnRecord
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTerminals
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.repository.FileEdit
import dev.locus.core.data.repository.ReceiptInputs
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskRecord
import dev.locus.feature.chat.agents.ExternalRow
import dev.locus.feature.chat.agents.externalRows
import dev.locus.feature.chat.agents.turnResult
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * What a run's result says, and in which colour, for every combination of its files, its tests, where they ran and how the
 * run ended, from the stored chat to the words (docs/design/task-receipt.md). Green only where all of it is true.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RunResultTableTest {
    private enum class Files { NONE, CHANGED, PARTLY, UNDONE }
    private enum class Tests { NONE, PASSED, FAILED, TIMED_OUT, OUTDATED, UNKNOWN }
    private enum class Place { PHONE, SSH, HELPER, AGENT }

    private data class Case(val files: Files, val tests: Tests, val place: Place, val end: TaskOutcome, val split: Boolean)

    /** Files, tests, end, title, the line under it, colour. The same in every place but for [agentTable]. */
    private val table = """
        NONE    NONE      DONE    | Done                             | 5m 12s                                                    | Live
        NONE    PASSED    DONE    | 44 tests passed                  | Done in 5m 12s                                            | Live
        NONE    FAILED    DONE    | 2 tests failed                   | Done in 5m 12s                                            | Critical
        NONE    TIMED_OUT DONE    | Tests timed out                  | Done in 5m 12s                                            | Caution
        NONE    UNKNOWN   DONE    | Done                             | 5m 12s                                                    | Neutral
        CHANGED NONE      DONE    | 3 files changed                  | Done in 5m 12s · no tests run                             | Neutral
        CHANGED PASSED    DONE    | 44 tests passed                  | Done in 5m 12s · 3 files changed                          | Live
        CHANGED FAILED    DONE    | 2 tests failed                   | Done in 5m 12s · 3 files changed                          | Critical
        CHANGED TIMED_OUT DONE    | Tests timed out                  | Done in 5m 12s · 3 files changed                          | Caution
        CHANGED OUTDATED  DONE    | Tests passed, then files changed | Done in 5m 12s · 3 files changed                          | Caution
        CHANGED UNKNOWN   DONE    | 3 files changed                  | Done in 5m 12s                                            | Neutral
        PARTLY  NONE      DONE    | 1 of 3 files undone              | Done in 5m 12s                                            | Neutral
        PARTLY  PASSED    DONE    | 1 of 3 files undone              | Done in 5m 12s · 44 tests passed before the undo          | Neutral
        PARTLY  FAILED    DONE    | 1 of 3 files undone              | Done in 5m 12s · 2 tests failed before the undo           | Neutral
        PARTLY  TIMED_OUT DONE    | 1 of 3 files undone              | Done in 5m 12s · tests timed out before the undo          | Neutral
        PARTLY  OUTDATED  DONE    | 1 of 3 files undone              | Done in 5m 12s · tests passed, then files changed         | Neutral
        PARTLY  UNKNOWN   DONE    | 1 of 3 files undone              | Done in 5m 12s                                            | Neutral
        UNDONE  NONE      DONE    | Undid the changes to 3 files     | Done in 5m 12s                                            | Neutral
        UNDONE  PASSED    DONE    | Undid the changes to 3 files     | Done in 5m 12s · 44 tests passed before the undo          | Neutral
        UNDONE  FAILED    DONE    | Undid the changes to 3 files     | Done in 5m 12s · 2 tests failed before the undo           | Neutral
        UNDONE  TIMED_OUT DONE    | Undid the changes to 3 files     | Done in 5m 12s · tests timed out before the undo          | Neutral
        UNDONE  OUTDATED  DONE    | Undid the changes to 3 files     | Done in 5m 12s · tests passed, then files changed         | Neutral
        UNDONE  UNKNOWN   DONE    | Undid the changes to 3 files     | Done in 5m 12s                                            | Neutral
        NONE    NONE      STOPPED | Stopped by you                   | 5m 12s                                                    | Neutral
        NONE    PASSED    STOPPED | Stopped by you                   | 5m 12s · 44 tests passed                                  | Neutral
        NONE    FAILED    STOPPED | Stopped by you                   | 5m 12s · 2 tests failed                                   | Neutral
        NONE    TIMED_OUT STOPPED | Stopped by you                   | 5m 12s · tests timed out                                  | Neutral
        NONE    UNKNOWN   STOPPED | Stopped by you                   | 5m 12s                                                    | Neutral
        CHANGED NONE      STOPPED | Stopped by you                   | 5m 12s · 3 files changed                                  | Neutral
        CHANGED PASSED    STOPPED | Stopped by you                   | 5m 12s · 3 files changed · 44 tests passed                | Neutral
        CHANGED FAILED    STOPPED | Stopped by you                   | 5m 12s · 3 files changed · 2 tests failed                 | Neutral
        CHANGED TIMED_OUT STOPPED | Stopped by you                   | 5m 12s · 3 files changed · tests timed out                | Neutral
        CHANGED OUTDATED  STOPPED | Stopped by you                   | 5m 12s · 3 files changed · tests passed, then files changed | Neutral
        CHANGED UNKNOWN   STOPPED | Stopped by you                   | 5m 12s · 3 files changed                                  | Neutral
        PARTLY  NONE      STOPPED | 1 of 3 files undone              | 5m 12s · Stopped by you                                   | Neutral
        PARTLY  PASSED    STOPPED | 1 of 3 files undone              | 5m 12s · Stopped by you · 44 tests passed before the undo | Neutral
        PARTLY  FAILED    STOPPED | 1 of 3 files undone              | 5m 12s · Stopped by you · 2 tests failed before the undo  | Neutral
        PARTLY  TIMED_OUT STOPPED | 1 of 3 files undone              | 5m 12s · Stopped by you · tests timed out before the undo | Neutral
        PARTLY  OUTDATED  STOPPED | 1 of 3 files undone              | 5m 12s · Stopped by you · tests passed, then files changed | Neutral
        PARTLY  UNKNOWN   STOPPED | 1 of 3 files undone              | 5m 12s · Stopped by you                                   | Neutral
        UNDONE  NONE      STOPPED | Undid the changes to 3 files     | 5m 12s · Stopped by you                                   | Neutral
        UNDONE  PASSED    STOPPED | Undid the changes to 3 files     | 5m 12s · Stopped by you · 44 tests passed before the undo | Neutral
        UNDONE  FAILED    STOPPED | Undid the changes to 3 files     | 5m 12s · Stopped by you · 2 tests failed before the undo  | Neutral
        UNDONE  TIMED_OUT STOPPED | Undid the changes to 3 files     | 5m 12s · Stopped by you · tests timed out before the undo | Neutral
        UNDONE  OUTDATED  STOPPED | Undid the changes to 3 files     | 5m 12s · Stopped by you · tests passed, then files changed | Neutral
        UNDONE  UNKNOWN   STOPPED | Undid the changes to 3 files     | 5m 12s · Stopped by you                                   | Neutral
        NONE    NONE      FAILED  | Failed                           | 5m 12s                                                    | Critical
        NONE    PASSED    FAILED  | Failed                           | 5m 12s · 44 tests passed                                  | Critical
        NONE    FAILED    FAILED  | Failed                           | 5m 12s · 2 tests failed                                   | Critical
        NONE    TIMED_OUT FAILED  | Failed                           | 5m 12s · tests timed out                                  | Critical
        NONE    UNKNOWN   FAILED  | Failed                           | 5m 12s                                                    | Critical
        CHANGED NONE      FAILED  | Failed                           | 5m 12s · 3 files changed                                  | Critical
        CHANGED PASSED    FAILED  | Failed                           | 5m 12s · 3 files changed · 44 tests passed                | Critical
        CHANGED FAILED    FAILED  | Failed                           | 5m 12s · 3 files changed · 2 tests failed                 | Critical
        CHANGED TIMED_OUT FAILED  | Failed                           | 5m 12s · 3 files changed · tests timed out                | Critical
        CHANGED OUTDATED  FAILED  | Failed                           | 5m 12s · 3 files changed · tests passed, then files changed | Critical
        CHANGED UNKNOWN   FAILED  | Failed                           | 5m 12s · 3 files changed                                  | Critical
        PARTLY  NONE      FAILED  | 1 of 3 files undone              | 5m 12s · Failed                                           | Neutral
        PARTLY  PASSED    FAILED  | 1 of 3 files undone              | 5m 12s · Failed · 44 tests passed before the undo         | Neutral
        PARTLY  FAILED    FAILED  | 1 of 3 files undone              | 5m 12s · Failed · 2 tests failed before the undo          | Neutral
        PARTLY  TIMED_OUT FAILED  | 1 of 3 files undone              | 5m 12s · Failed · tests timed out before the undo         | Neutral
        PARTLY  OUTDATED  FAILED  | 1 of 3 files undone              | 5m 12s · Failed · tests passed, then files changed        | Neutral
        PARTLY  UNKNOWN   FAILED  | 1 of 3 files undone              | 5m 12s · Failed                                           | Neutral
        UNDONE  NONE      FAILED  | Undid the changes to 3 files     | 5m 12s · Failed                                           | Neutral
        UNDONE  PASSED    FAILED  | Undid the changes to 3 files     | 5m 12s · Failed · 44 tests passed before the undo         | Neutral
        UNDONE  FAILED    FAILED  | Undid the changes to 3 files     | 5m 12s · Failed · 2 tests failed before the undo          | Neutral
        UNDONE  TIMED_OUT FAILED  | Undid the changes to 3 files     | 5m 12s · Failed · tests timed out before the undo         | Neutral
        UNDONE  OUTDATED  FAILED  | Undid the changes to 3 files     | 5m 12s · Failed · tests passed, then files changed        | Neutral
        UNDONE  UNKNOWN   FAILED  | Undid the changes to 3 files     | 5m 12s · Failed                                           | Neutral
    """

    /** A coding agent may run what Locus doesn't see: without a test in its steps nothing is claimed, and it isn't green. */
    private val agentTable = """
        NONE    NONE      DONE    | Done                             | 5m 12s                                                    | Neutral
        CHANGED NONE      DONE    | 3 files changed                  | Done in 5m 12s                                            | Neutral
    """

    private fun read(text: String): Map<String, RunRow> = text.lines().filter { it.isNotBlank() }.associate { line ->
        val cells = line.split('|').map { it.trim() }
        val (title, detail, tone) = cells.drop(1)
        cells[0].replace(Regex("\\s+"), " ") to RunRow(title, detail, Tone.valueOf(tone))
    }

    private data class RunRow(val title: String, val detail: String, val tone: Tone)

    private val cases = Files.entries.flatMap { f ->
        Tests.entries.flatMap { t ->
            Place.entries.flatMap { p -> ENDS.flatMap { e -> listOf(false, true).map { split -> Case(f, t, p, e, split) } } }
        }
    }.filterNot { it.tests == Tests.OUTDATED && it.files == Files.NONE || it.split && it.place == Place.AGENT }

    @Test
    fun `every combination says what is true, in the colour that goes with it`() {
        val expected = read(table)
        val agents = read(agentTable)
        val wrong = cases.mapNotNull { c ->
            val key = "${c.files} ${c.tests} ${c.end}"
            val want = (if (c.place == Place.AGENT) agents[key] else null) ?: expected.getValue(key)
            val got = shown(c).let { RunRow(it.title, it.detail, it.tone) }
            "$c\n  is    $got\n  wants $want".takeIf { got != want }
        }
        assertEquals("", wrong.joinToString("\n"))
        assertEquals(cases.size, 4 * 6 * 3 * 7 - 3 * 7)
    }

    @Test
    fun `green only where the tests passed on the files as they stand, or a run had nothing to test`() {
        val green = cases.filter { shown(it).tone == Tone.Live }
        assertEquals(setOf(TaskOutcome.DONE), green.map { it.end }.toSet())
        assertEquals(setOf("NONE NONE", "NONE PASSED", "CHANGED PASSED"), green.map { "${it.files} ${it.tests}" }.toSet())
    }

    private fun shown(c: Case): RunResult = if (c.place == Place.AGENT) agentRun(c) else locusRun(c)

    // ---- Locus's own run, stored as the app stores it --------------------------------------------

    private fun msg(id: String, role: Role, at: Long, vararg parts: Part) = Message(id, "c", role, parts.toList(), at)

    private fun edits(n: Int, at: Long, turn: String, files: Files, id: Long = 0) = (1..n).map { i ->
        TrackedChange(
            id + i, turn, "src/f$i.ts", TrackedChange.Kind.MODIFIED, 2, 1, null, binary = false, isDirectory = false,
            undone = files == Files.UNDONE || files == Files.PARTLY && i == 1, canUndo = true, updatedAt = at,
            edits = listOf(FileEdit("src/f$i.ts", if (id == 0L) "e$i" else "late", "edit_file", at)),
        )
    }

    /** The run: its edits, the tests, and for [Tests.OUTDATED] one more edit; [Case.split]: a message came before the tests. */
    private fun locusRun(c: Case): RunResult {
        val edited = c.files != Files.NONE
        val later = c.tests == Tests.OUTDATED
        val second = if (c.split) "a2" else "a1"
        val command = command(c)
        val messages = listOfNotNull(
            msg("u1", Role.USER, 10, Part.Text("Fix it")),
            msg("a1", Role.ASSISTANT, 20, Part.Text("On it."), *(if (edited) (1..3) else IntRange.EMPTY).map { Part.ToolCall("e$it", "edit_file", """{"path":"src/f$it.ts"}""") }.toTypedArray()),
            msg("t1", Role.TOOL, 30, *(if (edited) (1..3) else IntRange.EMPTY).map { Part.ToolResult("e$it", "edit_file", "Edited") }.toTypedArray()),
            msg("u2", Role.USER, 40, Part.Text("Run the tests too"), Part.Text(ModeNote.wrap(ModeNote.MID_TASK))).takeIf { c.split },
            msg("a2", Role.ASSISTANT, 50, *listOfNotNull(command.call).toTypedArray(), Part.Text("Testing.")),
            msg("t2", Role.TOOL, 60, *listOfNotNull(command.result).toTypedArray()),
            msg("a3", Role.ASSISTANT, 100, Part.ToolCall("late", "edit_file", """{"path":"src/f1.ts"}""")).takeIf { later },
            msg("t3", Role.TOOL, 110, Part.ToolResult("late", "edit_file", "Edited")).takeIf { later },
            msg("a4", Role.ASSISTANT, 120, Part.Text("There you go.")),
        )
        val changes = (if (edited) edits(3, 25, "a1", c.files) else emptyList()) + (if (later) edits(1, 105, second, c.files, id = 10) else emptyList())
        val helpers = listOf(TaskReceipts.Helper("h", "spawn", "Coder #1", emptyList())).takeIf { c.place == Place.HELPER }.orEmpty()
        val inputs = ReceiptInputs(listOf(TaskRecord("t", "c", 5, 312_005, c.end)), command.audit, helpers)
        val items = transcriptItems(messages, changes = changes.groupBy { it.turnId }, receipts = inputs.receipts(messages, changes))
        val receipt = items.firstNotNullOfOrNull { (it as? ChatItem.Changes)?.result } ?: items.filterIsInstance<ChatItem.Receipt>().single()
        return runResult(testResources, receipt)
    }

    private class Command(val call: Part.ToolCall? = null, val result: Part.ToolResult? = null, val audit: List<AuditEntry> = emptyList())

    private fun command(c: Case): Command {
        val (output, error) = when (c.tests) {
            Tests.NONE -> null to false
            Tests.PASSED, Tests.OUTDATED -> "Exit code 0 (13.0 s).\nTests:       44 passed, 44 total" to false
            Tests.FAILED -> "Exit code 1 (13.0 s).\nTests:       2 failed, 42 passed, 44 total" to true
            Tests.TIMED_OUT -> "Stopped after 120s (timeout)." to true
            Tests.UNKNOWN -> "Still running on build-server after 120s, as job j1." to false
        }
        val args = if (c.place == Place.SSH) """{"host":"build-server","command":"npm test"}""" else """{"command":"npm test"}"""
        val name = if (c.place == Place.SSH) if (c.tests == Tests.UNKNOWN) "ssh_job_start" else "ssh_exec" else "run_command"
        return when {
            output == null -> Command()
            c.place != Place.HELPER -> Command(Part.ToolCall("k", name, args), Part.ToolResult("k", name, output, isError = error))
            // The parent has only the helper's report; Activity has what it ran, with the start of its output.
            else -> Command(
                Part.ToolCall("spawn", "agent_spawn", """{"task":"Run the tests"}"""), Part.ToolResult("spawn", "agent_spawn", "All good."),
                listOf(AuditEntry("x", "h", "hk", name, args, ApprovalDecision.AUTO_ALLOWED, output, error, 52, 58)),
            )
        }
    }

    // ---- A coding agent's turn, from its steps ---------------------------------------------------

    private fun agentRun(c: Case): RunResult {
        fun edit(id: String, path: String) = AcpToolCall(id, "Edit $path", AcpToolKind.EDIT, AcpToolStatus.COMPLETED, locations = listOf(AcpLocation(path, null)))
        fun test(status: AcpToolStatus, vararg content: AcpToolContent) = AcpToolCall("k", "`npm test`", AcpToolKind.EXECUTE, status, content.toList(), input = """{"command":["bash","-lc","npm test"]}""")
        val passed = test(AcpToolStatus.COMPLETED, AcpToolContent.Terminal("t", "Tests:       44 passed, 44 total", exitCode = 0))
        val tests = when (c.tests) {
            Tests.NONE -> null
            Tests.PASSED, Tests.OUTDATED -> passed
            Tests.FAILED -> test(AcpToolStatus.FAILED, AcpToolContent.Text("Tests:       2 failed, 42 passed, 44 total"))
            Tests.TIMED_OUT -> test(AcpToolStatus.FAILED, AcpToolContent.Terminal("t", "${ExternalTerminals.RAN_TOO_LONG} 10 minutes.]", signal = ExternalTerminals.KILLED))
            Tests.UNKNOWN -> test(AcpToolStatus.COMPLETED, AcpToolContent.Text("done"))
        }
        val calls = listOfNotNull(
            *(if (c.files == Files.NONE) IntRange.EMPTY else (1..3)).map { edit("e$it", "/workspace/src/f$it.ts") }.toTypedArray(),
            tests, edit("late", "/workspace/src/f1.ts").takeIf { c.tests == Tests.OUTDATED },
        )
        val transcript = ExternalTranscript(items = listOf(ExternalItem.User("u0", "Fix it", 0)) + calls.map { ExternalItem.Tool(it.id, it) })
        val files = if (c.files == Files.NONE) emptyMap() else mapOf("u0" to edits(3, 25, "u0", c.files))
        val record = AgentTurnRecord("r", "u0", 0, 312_000, c.end, null, null, null)
        val row = externalRows(ExternalChatState(phase = ExternalPhase.Ready, transcript = transcript), files, mapOf("u0" to record)).last()
        val receipt = (row as? ExternalRow.Changes)?.result ?: row as ExternalRow.Receipt
        return turnResult(testResources, receipt.record, files["u0"].orEmpty(), receipt.checks)!!
    }

    private companion object {
        val ENDS = listOf(TaskOutcome.DONE, TaskOutcome.STOPPED, TaskOutcome.FAILED)
    }
}
