package dev.locus.core.data.needsyou

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.ToolRisk
import dev.locus.core.data.agent.ProposalApprover
import dev.locus.core.database.ProposalEntity
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The user's Approve answers only the call on the card, asking for nothing the card didn't show. */
class ProposedCallGateTest {
    private val proposal = Proposal.of(
        ProposalEntity(
            "p", "c", "t", "Morning plan", "k", "write_file", PLAN_ARGS, "Write notes/plan.md", null,
            "MUST_CONFIRM", "", null, 1, 2, "PENDING",
        ),
    )

    private fun request(tool: String = "write_file", args: String = PLAN_ARGS, flags: Set<ApprovalFlag>? = setOf(ApprovalFlag.MUST_CONFIRM)) =
        ApprovalRequest("c", "call-1", tool, ToolRisk.WRITE, "Write", args, flags = flags)

    @Test
    fun `the proposed call, asking for what the card showed, is approved`() = runTest {
        val gate = ProposalApprover.ProposedCallGate(proposal)
        assertTrue(gate.request(request(flags = setOf(ApprovalFlag.MUST_CONFIRM, ApprovalFlag.ESCALATED))))
        assertNull(gate.refusal)
    }

    @Test
    fun `another tool, or the same tool with other arguments, isn't the call that was proposed`() = runTest {
        for (r in listOf(request(tool = "edit_file"), request(args = """{"path":"notes/plan.md","content":"Sell milk"}"""))) {
            val gate = ProposalApprover.ProposedCallGate(proposal)
            assertFalse(gate.request(r))
            assertEquals("It isn't the call that was proposed.", gate.refusal)
        }
    }

    @Test
    fun `a request with unknown flags is taken to ask for every confirmation`() = runTest {
        val gate = ProposalApprover.ProposedCallGate(proposal)
        assertFalse(gate.request(request(flags = null)))
        val refusal = gate.refusal!!
        assertTrue(refusal.startsWith("Since it was proposed, it also needs a confirmation for something the card didn't show ("), refusal)
        assertTrue(ApprovalFlag.TAINTED.label in refusal, refusal)
        assertFalse(ApprovalFlag.MUST_CONFIRM.label in refusal, refusal)
    }
}
