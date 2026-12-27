package dev.locus.core.data.needsyou

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ChatPolicy
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.data.agent.ProposalApproval
import dev.locus.core.data.needsyou.ApproverFixture.Companion.approverFixture
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.ProjectPolicy
import dev.locus.core.model.ProjectRule
import dev.locus.core.model.RuleTrigger
import dev.locus.core.model.ToolGroup
import dev.locus.core.model.Workflow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * An approved proposal still meets its chat's and project's limits as they are when it runs: plan mode, tools switched
 * off for the chat, a temporary chat, the project's connectors and its block rules. Each is refused, not run. A chat's
 * running workflow refuses nothing, but its own reason to ask is part of what the user approved.
 */
class ProposalApproverLimitsTest {
    private fun assertBlocked(result: ProposalApproval, startsWith: String) {
        assertTrue(result is ProposalApproval.Blocked, result.toString())
        assertTrue(result.reason.startsWith(startsWith), result.reason)
    }

    private fun ApproverFixture.audits(tool: String) = graph.database.auditRows.filter { it.toolName == tool }

    @Test
    fun `a chat in plan mode refuses an approved write`() = runTest {
        val f = approverFixture()
        val chat = f.chat()
        val id = f.propose(chat)
        f.graph.conversations.setPlanMode(chat, true)
        assertBlocked(f.approver.approve(id, TestSlot(this)), "Not allowed in plan mode")
        assertFalse(f.graph.workspace.resolve("notes/plan.md").exists())
        assertEquals(ProposalStatus.FAILED, f.proposal(id).status)
        assertEquals(ApprovalDecision.POLICY_DENIED.name, f.audits("write_file").single().decision)
    }

    @Test
    fun `a tool group switched off for the chat refuses an approved call`() = runTest {
        val f = approverFixture()
        val chat = f.chat()
        val id = f.propose(chat, "memory_save", """{"topic":"shopping","summary":"Buy milk","content":"Buy milk"}""")
        f.graph.conversations.setDisabledTools(chat, setOf(ToolGroup.MEMORY.key))
        assertBlocked(f.approver.approve(id, TestSlot(this)), "Not allowed: the user switched off Memory and skills for this chat.")
        assertFalse(f.graph.home.memoryDir.walk().any { it.isFile && "Buy milk" in it.readText() })
    }

    @Test
    fun `a temporary chat refuses an approved memory save`() = runTest {
        val f = approverFixture()
        val chat = f.chat(temporary = true)
        val id = f.propose(chat, "memory_save", """{"topic":"shopping","summary":"Buy milk","content":"Buy milk"}""")
        val result = f.approver.approve(id, TestSlot(this))
        assertEquals(ProposalApproval.Blocked(assertNotNull(ChatPolicy.temporaryDenial("memory_save", temporary = true))), result)
        assertFalse(f.graph.home.memoryDir.walk().any { it.isFile && "Buy milk" in it.readText() })
    }

    @Test
    fun `a connector the project doesn't allow is refused`() = runTest {
        val f = approverFixture()
        val project = assertNotNull(f.graph.projects.create("Garden"))
        val chat = f.chat(project.id)
        val id = f.propose(chat, "connector_call", """{"connector":"weather","operation":"get","arguments":{}}""")
        f.graph.settingsRepository.setProjectPolicy(project.id, ProjectPolicy(allowedConnectors = emptySet()))
        assertBlocked(f.approver.approve(id, TestSlot(this)), "Not allowed: the connector “weather” isn't enabled for this project.")
        assertEquals(ProposalStatus.FAILED, f.proposal(id).status)
    }

    @Test
    fun `a project block rule stops an approved command`() = runTest {
        val f = approverFixture()
        val project = assertNotNull(f.graph.projects.create("Garden"))
        val chat = f.chat(project.id)
        val id = f.propose(chat, "run_command", """{"command":"rm -rf build"}""")
        val rule = ProjectRule("r", "No deletes", RuleTrigger.BEFORE_COMMAND, pattern = "rm", message = "Ask me first")
        f.graph.settingsRepository.setProjectRules(project.id, listOf(rule))
        assertBlocked(f.approver.approve(id, TestSlot(this)), "Not allowed: the project rule “No deletes” blocks this command: Ask me first.")
        assertEquals(ApprovalDecision.POLICY_DENIED.name, f.audits("run_command").single().decision)
    }

    /** Approves the write proposed in a chat that runs a workflow with [tools] and [approvals]; the request the checks built for it. */
    private suspend fun TestScope.approvedUnder(tools: List<String>, approvals: List<String> = emptyList()): ApprovalRequest {
        val f = approverFixture()
        val chat = f.chat()
        val workflow = WorkflowRender.render(Workflow(id = "w", name = "Weekly plan", goal = "Plan the week", tools = tools, approvals = approvals), emptyMap())
        f.graph.conversations.appendUserMessage(chat, workflow.text, extraNotes = listOf(workflow.note))
        val id = f.propose(chat)
        val requests = mutableListOf<ApprovalRequest>()
        f.approver.onRequest = { requests += it }
        assertEquals(ProposalApproval.Ran, f.approver.approve(id, TestSlot(this)))
        assertEquals("Buy milk", f.graph.workspace.resolve("notes/plan.md").readText())
        assertEquals(ApprovalDecision.USER_APPROVED.name, f.audits("write_file").single().decision)
        return requests.single().also { assertEquals(setOf(ApprovalFlag.ESCALATED), it.flags) }
    }

    @Test
    fun `a call outside the tools of the chat's workflow asks with the workflow's reason`() = runTest {
        val summary = approvedUnder(tools = listOf("web_search")).summary
        assertTrue(summary.endsWith("\nwrite_file isn't one of the workflow “Weekly plan”'s tools, so it needs your approval."), summary)
    }

    @Test
    fun `an approval point of the chat's workflow asks with the workflow's reason, though the tool is on its list`() = runTest {
        val summary = approvedUnder(tools = listOf("write_file"), approvals = listOf("write_file")).summary
        assertTrue(summary.endsWith("\nThe workflow “Weekly plan” asks before this step: it needed your approval when the workflow was saved."), summary)
    }

    @Test
    fun `a call the chat's workflow allows still asks, as a proposal`() = runTest {
        val summary = approvedUnder(tools = listOf("write_file")).summary
        assertTrue(summary.endsWith("\nProposed by a scheduled or triggered run; the user approved it in Needs you."), summary)
    }
}
