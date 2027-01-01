package dev.locus.feature.chat

import dev.locus.core.agent.TaskReceipts
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ReceiptApprovals
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.Role
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.TokenUsage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Where task receipts sit in the transcript, what they link to, and how a chat export shows them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceiptItemsTest {
    private fun msg(id: String, role: Role, at: Long, vararg parts: Part, usage: TokenUsage? = null) =
        Message(id, "c", role, parts.toList(), at, usage = usage, reply = if (role == Role.ASSISTANT) ReplyInfo("p", "claude-x") else null)

    private val messages = listOf(
        msg("u1", Role.USER, 10, Part.Text("Fix the tests")),
        msg("a1", Role.ASSISTANT, 20, Part.ToolCall("c1", "run_command", """{"command":"./gradlew test"}"""), Part.ToolCall("c2", "write_file", """{"path":"a.kt"}"""), usage = TokenUsage(1_000, 50)),
        msg("t1", Role.TOOL, 30, Part.ToolResult("c1", "run_command", "Exit code 0 (2.0 s)\nok"), Part.ToolResult("c2", "write_file", "Wrote a.kt")),
        msg("a2", Role.ASSISTANT, 40, Part.Text("Fixed."), usage = TokenUsage(1_200, 20)),
        // A second task that failed before the model answered.
        msg("u2", Role.USER, 100, Part.Text("Now the docs")),
    )
    private val change = TrackedChange(1, "a1", "a.kt", TrackedChange.Kind.MODIFIED, 3, 1, null, binary = false, isDirectory = false, undone = false, canUndo = true)
    private val records = listOf(
        TaskRecord("t1", "c", 5, 50, TaskOutcome.DONE),
        TaskRecord("t2", "c", 95, 110, TaskOutcome.FAILED, "Quota exceeded"),
    )
    private val audit = listOf(
        AuditEntry("x", "c", "c2", "write_file", "{}", ApprovalDecision.USER_APPROVED, "", false, 25, 26),
    )
    private val receipts = TaskReceipts.build(records, messages, audit, mapOf("a1" to listOf("a.kt")))
    private val items = transcriptItems(messages, changes = mapOf("a1" to listOf(change)), receipts = receipts)

    @Test
    fun `a receipt follows everything its turn shows, and a failed task's follows the user's message`() {
        val keys = items.map { it.key }
        assertEquals(listOf("u1", "a1:c1", "a1:c2", "a2", "a1:changes", "receipt:t1", "u2", "receipt:t2"), keys)
        val failed = items.last()
        assertIs<ChatItem.Receipt>(failed)
        assertFalse(failed.attached)
        assertEquals("Failed · 0s", TaskReceipts.summary(failed.receipt))
    }

    @Test
    fun `a task that finished with a reply has no row of its own - the reply's meta line carries it`() {
        val reply = items.filterIsInstance<ChatItem.Assistant>().single()
        assertEquals("t1", reply.receipt?.taskId)
        assertTrue(items.filterIsInstance<ChatItem.Receipt>().first().attached)
        val rows = groupSteps(items)
        assertFalse(rows.any { it.key == "receipt:t1" })
        // A failed task keeps a status line.
        assertTrue(rows.any { it.key == "receipt:t2" })
        // One fact under the reply: with no price known, the task's time ("cost unknown" is never shown there).
        assertEquals("0s", replyFact(testResources, reply.usage, null, reply.receipt))
        // With a price, the cost.
        val priced = reply.receipt!!.copy(cost = dev.locus.core.model.ReceiptCost(0.042, partial = false))
        assertEquals("≈$0.04", replyFact(testResources, reply.usage, null, priced))
        // Without a task, what the turn used.
        assertEquals("8.7k tokens", replyFact(testResources, TurnUsage(8_700, 15, 8_685, 0), null, null))
        assertEquals(null, replyFact(testResources, null, null, null))
    }

    @Test
    fun `the run's result heads its changed files, and the next message makes it history`() {
        val changes = items.filterIsInstance<ChatItem.Changes>().single()
        assertEquals("t1", changes.result?.receipt?.taskId)
        assertEquals(listOf(dev.locus.core.model.CheckEnd(dev.locus.core.model.Verification.Kind.TEST, dev.locus.core.model.CheckState.PASSED)), changes.result?.receipt?.checkEnds)
        assertFalse(changes.result!!.current)
        // The reply over it doesn't say the run's time again.
        assertTrue(items.filterIsInstance<ChatItem.Assistant>().single().resultBelow)
        // Before that message it's the chat's latest result, under the same key as while the run went on.
        val last = transcriptItems(messages.dropLast(1), changes = mapOf("a1" to listOf(change)), receipts = receipts.take(1))
        assertTrue(last.filterIsInstance<ChatItem.Changes>().single().result!!.current)
        val running = transcriptItems(messages.dropLast(1), changes = mapOf("a1" to listOf(change)))
        assertEquals("a1:changes", running.filterIsInstance<ChatItem.Changes>().single().key)
        assertEquals(null, running.filterIsInstance<ChatItem.Changes>().single().result)
    }

    @Test
    fun `a run that only answered has no result, one that only ran checks has its own row`() {
        val answer = listOf(messages[0], messages[3])
        val plain = TaskReceipts.build(records.take(1), answer, emptyList(), emptyMap())
        val answered = transcriptItems(answer, receipts = plain)
        assertFalse(answered.filterIsInstance<ChatItem.Assistant>().single().resultBelow)
        assertEquals(listOf("u1", "a2"), groupSteps(answered).map { it.key })

        val checked = messages.take(4).map { m -> m.copy(parts = m.parts.filterNot { it is Part.ToolCall && it.id == "c2" || it is Part.ToolResult && it.callId == "c2" }) }
        val rows = groupSteps(transcriptItems(checked, receipts = TaskReceipts.build(records.take(1), checked, emptyList(), emptyMap())))
        assertEquals("receipt:t1", rows.last().key)
    }

    @Test
    fun `it links to the changes card, the verification card and the task's Activity entries`() {
        val done = items.filterIsInstance<ChatItem.Receipt>().first()
        assertEquals("a1:changes", done.changesKey)
        assertEquals("a1:c1", done.checkKey)
        assertTrue(items.any { it.key == done.changesKey && it is ChatItem.Changes })
        assertTrue(items.any { it.key == done.checkKey && it is ChatItem.Verification })
        val links = approvalLinks(testResources, done.receipt)
        assertEquals(listOf("1 asked", "1 you approved"), links.map { it.text })
        val approved = links[1].filter
        // Activity names the filter in the screen's language.
        assertEquals(listOf("Asked you", "You approved"), links.map { it.filter.label })
        assertEquals(ReceiptApprovals.APPROVED, approved.decisions)
        assertEquals(5L to 50L, approved.since to approved.until)
        assertEquals("c", approved.conversationId)
    }

    @Test
    fun `a reply's details hold its tokens, the cache share and an on-device reply's speed`() {
        val speed = dev.locus.core.ondevice.TurnSpeed(dev.locus.core.ondevice.Accelerator.GPU, null, null, 40, 18.2, measured = false)
        // The footer says only the speed; the details sheet has the rest.
        assertEquals("≈18 tok/s", replyFact(testResources, TurnUsage(1_200, 70, 1_000, 640), speed, null))
        assertEquals(
            listOf("Tokens in" to "1.2k · 64% from cache", "Tokens out" to "70", "Speed" to "GPU · ≈18 tok/s"),
            replyDetails(testResources, TurnUsage(1_200, 70, 1_000, 640), speed),
        )
        assertEquals(emptyList(), replyDetails(testResources, null, null))
        // Some servers report no input tokens: no share from cache then.
        for (usage in listOf(TurnUsage(0, 5, 0, 0), TurnUsage(0, 5, 100, 0))) {
            assertEquals(listOf("0", "5"), replyDetails(testResources, usage, null).map { it.second })
        }
        // With a prefill speed too, as core/ondevice words it.
        val both = speed.copy(prefillPerSecond = 240.0)
        assertEquals(dev.locus.core.ondevice.OnDeviceFormat.turnLine(both), speedLine(testResources, both))
    }

    @Test
    fun `a failed task says why in words, whatever the provider said`() {
        val failed = receipts.single { it.taskId == "t2" }
        assertEquals("Failed: Quota exceeded", receiptOutcomeText(testResources, failed))
        assertEquals(
            "Failed: The provider was overloaded. Try again later, or switch model",
            receiptOutcomeText(testResources, failed.copy(detail = "HTTP 529: Overloaded")),
        )
        assertEquals(
            "The provider's rate limit was reached. Wait a minute and try again, or switch model.",
            providerFailureInWords(testResources, "HTTP 429: slow down"),
        )
        // A quota is not a rate limit: it stays as the provider said it (minus any ids).
        assertEquals("HTTP 429: You exceeded your quota", providerFailureInWords(testResources, "HTTP 429: You exceeded your quota (request id req_1)"))
        // A task that did not fail keeps core/agent's outcome line.
        assertEquals(TaskReceipts.outcomeLine(receipts.single { it.taskId == "t1" }), receiptOutcomeText(testResources, receipts.single { it.taskId == "t1" }))
    }

    @Test
    fun `the receipt doesn't change what a turn ends with`() {
        // The reply still carries the turn's branch controls.
        val reply = items.filterIsInstance<ChatItem.Assistant>().single()
        assertTrue(reply.turn != null)
        assertFalse(items.any { it is ChatItem.TurnEnd && it.key.startsWith("a1") })
    }

    @Test
    fun `a chat export has a short receipt block after the task`() {
        val md = ChatExport.markdown("Tests", 0, items, ZoneOffset.UTC)
        assertTrue(
            "- Changed `a.kt` (+3 −1)\n\n_Task receipt: Done · 0s · 1 file · tests passed · 1 approval · cost unknown_\n- Steps: 2\n" in md,
            md,
        )
        assertTrue("- Approvals: 1 asked · 1 you approved\n" in md, md)
        assertTrue("**You:**\n\nNow the docs\n\n_Task receipt: Failed · 0s_\n- Outcome: Failed: Quota exceeded" in md, md)
    }

    @Test
    fun `a receipt's cost says what was charged and what is rough`() {
        fun line(cost: dev.locus.core.model.ReceiptCost) = receiptExportText(testResources, receipts.first().copy(cost = cost)).lines().single { it.startsWith("- Cost: ") }.removePrefix("- Cost: ")
        val cost = dev.locus.core.model.ReceiptCost(0.042, partial = false)
        assertEquals("$0.04 · charged by OpenRouter", line(cost.copy(charged = dev.locus.core.model.ChargedPart.ALL)))
        assertEquals("≈$0.04 · estimate from models.dev prices · includes what OpenRouter charged", line(cost.copy(charged = dev.locus.core.model.ChargedPart.SOME)))
        assertEquals("≈$0.04 · estimate from models.dev prices · rough, because the exact price of a request isn't known", line(cost.copy(rough = true)))
        assertEquals("≈$0.04+ · estimate from models.dev prices · at least this much, because not every price is known", line(cost.copy(rough = true, partial = true)))
    }

    @Test
    fun `an exported receipt says when its cost rests on estimated Gemini cache writes`() {
        val cost = dev.locus.core.model.ReceiptCost(0.042, partial = false)
        val note = "Gemini cache writes estimated from the prompt size"
        assertFalse(note in receiptExportText(testResources, receipts.first().copy(cost = cost)))
        assertTrue(note in receiptExportText(testResources, receipts.first().copy(cost = cost.copy(writesEstimated = true))))
        // Only the plan's model was Gemini 4: the plan-and-run total says so.
        val plan = dev.locus.core.model.ReceiptPlan(listOf("gemini-4-neon"), cost.copy(writesEstimated = true), 1)
        assertTrue(note in receiptExportText(testResources, receipts.first().copy(cost = cost, plan = plan)))
    }
}
