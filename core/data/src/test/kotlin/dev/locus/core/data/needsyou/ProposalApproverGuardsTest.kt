package dev.locus.core.data.needsyou

import dev.locus.core.agent.Proposals
import dev.locus.core.data.agent.ProposalApproval
import dev.locus.core.data.needsyou.ApproverFixture.Companion.approverFixture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ProposalApprover's guards once Approve is tapped: the claim that lets exactly one tap through, a stop in the middle,
 * a call that throws, and a chat or folder that changed since the card was made (docs/design/needs-you.md).
 */
class ProposalApproverGuardsTest {
    @Test
    fun `a proposal that expires between the tap and the claim is expired, not gone`() = runTest {
        val f = approverFixture()
        val chat = f.chat()
        val id = f.propose(chat)
        val slot = TestSlot(this, before = { f.graph.proposalClock += Proposals.EXPIRY_MS })
        assertEquals(ProposalApproval.Expired, f.approver.approve(id, slot))
        assertEquals(ProposalStatus.PENDING, f.proposal(id).status)
        assertEquals(0, slot.updates)
        assertFalse(f.graph.workspace.resolve("notes/plan.md").exists())
    }

    @Test
    fun `a proposal another tap settled between the tap and the claim is gone`() = runTest {
        val f = approverFixture()
        val chat = f.chat()
        val id = f.propose(chat)
        val slot = TestSlot(this, before = { assertTrue(f.proposals.decline(id)) })
        assertEquals(ProposalApproval.Gone, f.approver.approve(id, slot))
        assertEquals(ProposalStatus.DECLINED, f.proposal(id).status)
        assertEquals(0, slot.updates)
    }

    @Test
    fun `a stop while it runs records that it stopped, even though the run is cancelled`() = runTest {
        val f = approverFixture()
        val chat = f.chat()
        val id = f.propose(chat)
        // The first state change (the tool shown as running) is where the user stops it.
        val slot = TestSlot(this, onUpdate = { s -> if (s.updates == 1) s.held!!.cancel() })
        assertFailsWith<CancellationException> { f.approver.approve(id, slot) }
        val p = f.proposal(id)
        assertEquals(ProposalStatus.FAILED, p.status)
        assertEquals("Stopped before it finished.", p.outcome)
    }

    @Test
    fun `a call that throws is failed with the error, and its chat isn't told`() = runTest {
        val f = approverFixture()
        val chat = f.chat()
        val id = f.propose(chat)
        val before = f.history(chat).size
        val slot = TestSlot(this, onUpdate = { error("disk on fire") })
        assertEquals(ProposalApproval.Failed("IllegalStateException: disk on fire"), f.approver.approve(id, slot))
        val p = f.proposal(id)
        assertEquals(ProposalStatus.FAILED, p.status)
        assertEquals("IllegalStateException: disk on fire", p.outcome)
        assertEquals(before, f.history(chat).size)
    }

    @Test
    fun `an error that isn't an exception is not caught`() = runTest {
        val f = approverFixture()
        val id = f.propose(f.chat())
        val slot = TestSlot(this, onUpdate = { throw AssertionError("fatal") })
        assertFailsWith<AssertionError> { f.approver.approve(id, slot) }
        // Left claimed: it never runs again, and startup marks it interrupted.
        assertEquals(ProposalStatus.RUNNING, f.proposal(id).status)
    }

    @Test
    fun `a proposal whose chat is deleted just after the claim is blocked and never runs`() = runTest {
        val f = approverFixture()
        val chat = f.chat()
        val id = f.propose(chat)
        f.dao.afterClaim = { f.graph.conversations.delete(chat) }
        val slot = TestSlot(this)
        assertEquals(ProposalApproval.Blocked("Its chat was deleted."), f.approver.approve(id, slot))
        assertNull(f.proposals.get(id), "the proposal went with its chat")
        assertEquals(0, slot.updates)
        assertFalse(f.graph.workspace.resolve("notes/plan.md").exists())
    }

    @Test
    fun `a write that now lands in a folder connected from the phone's storage is blocked, and the chat says why`() = runTest {
        val f = approverFixture()
        val vault = f.graph.root.resolve("phone/Documents/Vault").apply { mkdirs() }
        val uri = f.graph.folderGrants.uriOf(vault)
        f.graph.connectedFolders.connect(uri, "vault", readOnly = false, source = f.graph.connectedFolders.describe(uri).source)
        val chat = f.chat()
        val id = f.propose(chat, args = """{"path":"folders/vault/plan.md","content":"Buy milk"}""")

        val why = "It now writes to a folder connected from the phone's storage, which a proposal can't. Ask for it in a chat."
        assertEquals(ProposalApproval.Blocked(why), f.approver.approve(id, TestSlot(this)))
        assertFalse(vault.resolve("plan.md").exists())
        assertEquals(ProposalStatus.FAILED, f.proposal(id).status)
        assertEquals(dev.locus.core.model.ModeNote.result(Proposals.blockedNote("write_file", "call-1", why)), f.lastTexts(chat).last())
    }

    @Test
    fun `arguments that aren't a JSON object aren't taken for a connected write, and the checks refuse them`() = runTest {
        val f = approverFixture()
        val chat = f.chat()
        val id = f.propose(chat, args = "not json")
        val result = f.approver.approve(id, TestSlot(this))
        assertTrue(result is ProposalApproval.Blocked, result.toString())
        assertTrue("INVALID_JSON" in result.reason, result.reason)
        assertEquals(ProposalStatus.FAILED, f.proposal(id).status)
    }
}
