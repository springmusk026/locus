package dev.locus.core.agent

import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.CheckEnd
import dev.locus.core.model.CheckState
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProjectRules
import dev.locus.core.model.Role
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.Verification.Kind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A receipt's checks come from every place the task can run a command, and what can't be read is said to be unknown. */
class TaskChecksTest {
    /** One step of the chat's agent: a tool, its command and what it answered (null: nothing, it was cut off). */
    private class Step(val tool: String, val command: String, val result: String?, val error: Boolean = false, val at: Long = 0)

    private val ok = "Exit code 0 (2.0 s).\n==== 44 passed in 1.0s ===="
    private val bad = "Exit code 1 (2.0 s).\n==== 2 failed, 42 passed in 1.0s ===="

    private fun receipt(vararg steps: Step, audit: List<AuditEntry> = emptyList(), helperRequests: Int = 1): TaskReceipt {
        val messages = listOf(Message("u", "c", Role.USER, listOf(Part.Text("Go")), 1)) + steps.flatMapIndexed { i, s ->
            val at = s.at.takeIf { it > 0 } ?: (10L + 10 * i)
            listOfNotNull(
                Message("a$i", "c", Role.ASSISTANT, listOf(Part.ToolCall("c$i", s.tool, """{${if (s.tool.startsWith("ssh")) "\"host\":\"web\"," else ""}"command":"${s.command}"}""")), at),
                s.result?.let { Message("t$i", "c", Role.TOOL, listOf(Part.ToolResult("c$i", s.tool, it, isError = s.error)), at + 5) },
            )
        }
        val helper = TaskReceipts.Helper("h", "c0", "Coder #1", List(helperRequests) { TaskReceipts.Usage("p", "m", TokenUsage(1, 1), 12L + it) })
        return TaskReceipts.build(listOf(TaskRecord("t", "c", 0, 1_000, TaskOutcome.DONE)), messages, audit, helpers = listOf(helper)).single()
    }

    private fun entry(id: String, command: String, result: String, at: Long, chat: String = "h", tool: String = "run_command") =
        AuditEntry("x$id", chat, id, tool, """{"command":"$command"}""", ApprovalDecision.AUTO_ALLOWED, result, isError = !result.startsWith("Exit code 0"), startedAt = at, finishedAt = at + 1)

    private val spawn = Step("agent_spawn", "", "Report")

    @Test
    fun `tests over SSH count like the ones here`() {
        assertEquals(listOf(CheckEnd(Kind.TEST, CheckState.FAILED, 2)), receipt(Step("ssh_exec", "pytest", bad, error = true)).checkEnds)
        assertEquals("tests failed", TaskReceipts.checksLabel(receipt(Step("ssh_exec", "pytest", bad, error = true))))
        // A pass here doesn't clear a failure there.
        val both = receipt(Step("ssh_exec", "pytest", bad, error = true), Step("run_command", "pytest", ok))
        assertEquals(CheckState.UNCLEAR, both.checkEnds.single().state)
    }

    @Test
    fun `a pass in one folder doesn't clear a failure in another`() {
        fun state(first: String, then: String) = receipt(Step("run_command", first, bad, error = true), Step("run_command", then, ok)).checkEnds.single().state
        assertEquals(CheckState.UNCLEAR, state("cd web && pytest", "cd api && pytest"))
        assertEquals(CheckState.UNCLEAR, state("cd web && pytest", "pytest"))
        assertEquals(CheckState.PASSED, state("cd web && pytest", "cd /workspace/web/ && pytest"))
    }

    @Test
    fun `a helper's and a rule's checks count, in the order they ran`() {
        val failed = receipt(spawn, audit = listOf(entry("h1", "pytest", ok, 20), entry("h2", "pytest", bad, 30)))
        assertEquals(listOf(CheckState.FAILED), failed.checkEnds.map { it.state })
        assertFalse(failed.checks.any { it.inChat })
        val fixed = receipt(spawn, Step("run_command", "pytest", ok, at = 50), audit = listOf(entry("h1", "pytest", bad, 20)))
        assertEquals(CheckState.PASSED, fixed.checkEnds.single().state.takeIf { fixed.checks.last().inChat })
        val rule = receipt(spawn, audit = listOf(entry("rule:1", "npm run lint", "Exit code 1\n2 problems", 20, chat = "c", tool = ProjectRules.ENTRY)))
        assertEquals("checks failed", TaskReceipts.checksLabel(rule))
    }

    @Test
    fun `what a helper did after its tests may have changed files`() {
        val r = receipt(spawn, audit = listOf(entry("h1", "pytest", ok, 20), entry("h2", "./gen.sh", "Exit code 0 (1.0 s).", 30)))
        assertEquals(CheckState.MAYBE_OUTDATED, r.checkEnds.single().state)
        assertEquals(CheckState.PASSED, receipt(spawn, audit = listOf(entry("h1", "pytest", ok, 20), entry("h2", "git status", "Exit code 0 (1.0 s).", 30))).checkEnds.single().state)
    }

    @Test
    fun `it says when something may have been tested and nothing tells how`() {
        fun unknown(vararg s: Step, audit: List<AuditEntry> = emptyList(), requests: Int = 1) = receipt(*s, audit = audit, helperRequests = requests).checksUnknown
        // Known: reads, installs, commits, and a call that was refused.
        assertFalse(unknown(Step("run_command", "npm install && git commit -m x", "Exit code 0 (1.0 s).")))
        assertFalse(unknown(Step("run_command", "./ci.sh", "The user declined this.", error = true)))
        assertFalse(unknown(Step("linux_service_start", "npm run dev", "Started.")))
        // Not known: a script of the project's own, a job on a machine, a run that never answered, a connector that runs things.
        assertTrue(unknown(Step("run_command", "./ci.sh", "Exit code 0 (1.0 s).")))
        assertTrue(unknown(Step("run_command", "sh -c 'npm test'", "Exit code 0 (1.0 s).")))
        assertTrue(unknown(Step("ssh_job_start", "npm test", "Started job j1.")))
        assertTrue(unknown(Step("run_command", "npm test", null)))
        assertTrue(unknown(Step("mcp_ci_run_tests", "", "ok")))
        assertTrue(unknown(spawn, audit = listOf(entry("h1", "./ci.sh", "Exit code 0 (1.0 s).", 20))))
        // A helper that worked in steps and left nothing in Activity.
        assertTrue(unknown(spawn, requests = 3))
        // Tests that ran and passed afterwards say it all; ones still going on a machine don't.
        assertFalse(unknown(Step("run_command", "./gen.sh", "Exit code 0 (1.0 s)."), Step("run_command", "pytest", ok)))
        assertTrue(unknown(Step("run_command", "pytest", ok), Step("ssh_job_start", "pytest", "Started job j1.")))
    }
}
