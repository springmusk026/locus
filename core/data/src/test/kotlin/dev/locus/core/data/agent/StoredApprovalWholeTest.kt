package dev.locus.core.data.agent

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.FileDiff
import dev.locus.core.agent.ParkedStep
import dev.locus.core.agent.ProposalDraft
import dev.locus.core.agent.answerableOutside
import dev.locus.core.data.needsyou.Proposal
import dev.locus.core.data.needsyou.ProposalOrigin
import dev.locus.core.model.ToolRisk
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** An approval kept for later (a parked card, a scheduled run's proposal) asks with every word it had. */
class StoredApprovalWholeTest {
    @get:Rule val tmp = TemporaryFolder()

    private val why = "This sends an email. " + "It names everyone it goes to. ".repeat(60)
    private val message = "Hi Bo,\n\n" + "a long line of the message. ".repeat(200) + "THE END"
    private val rows = listOf(ApprovalPreview.Row("To", "bo@x.dev", outward = true), ApprovalPreview.Row("Message", message))

    private fun request(preview: ApprovalPreview?, arguments: String = "{}") =
        ApprovalRequest("c", "t", "email_send", ToolRisk.NETWORK, "Send “Keys”\n$why", arguments, flags = setOf(ApprovalFlag.MUST_CONFIRM), preview = preview, why = why)

    private fun parked(request: ApprovalRequest): ApprovalRequest {
        ParkedRuns(tmp.root).park(ParkedStep("a", request, emptyList()))
        // As a new process reads it.
        return ParkedRuns(tmp.root).load().single().request()
    }

    @Test
    fun `a parked card keeps its reason and its message`() {
        val back = parked(request(ApprovalPreview(rows)))
        assertEquals(why, back.why)
        assertEquals(rows.map { it.value to it.outward }, back.preview?.rows?.map { it.value to it.outward })
    }

    @Test
    fun `a parked file change, whose diff isn't kept, still can't be allowed outside Locus`() {
        val write = request(ApprovalPreview(emptyList(), diff = FileDiff("a.txt", FileDiff.State.CHANGE)), """{"path":"a.txt","content":"all of it"}""")
            .copy(summary = "Edit a.txt", flags = emptySet(), why = null)
        assertFalse(write.answerableOutside)
        assertFalse(parked(write).answerableOutside)
    }

    @Test
    fun `a proposal keeps its reason and its message`() {
        val draft = ProposalDraft("c", "t", "email_send", "{}", "Send “Keys”", why, setOf(ApprovalFlag.MUST_CONFIRM), emptySet(), ApprovalPreview(rows))
        val back = Proposal.of(Proposal.entity("p", draft, ProposalOrigin("task", "Inbox"), 1, 2)).request()
        assertEquals(why, back.why)
        assertEquals("Send “Keys”\n$why", back.summary)
        assertEquals(message, back.preview?.rows?.last()?.value)
    }
}
