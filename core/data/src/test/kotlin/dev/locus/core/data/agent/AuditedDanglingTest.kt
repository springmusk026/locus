package dev.locus.core.data.agent

import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

/**
 * What the audit log says about a chat's calls without a result, in chats saved before call ids were unique (#521):
 * an id an earlier step used, ran and answered must not lend that step's audit entry to a later call with the same id.
 */
class AuditedDanglingTest {
    private fun audit(chat: String, call: String, decision: ApprovalDecision, at: Long) =
        AuditEntry("a-$call-$at", chat, call, "read_file", "{}", decision, "", false, at, at + 1)

    @Test
    fun `a reused id's earlier audit entry doesn't count for a later call that never ran`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.conversations.create(null).id
        // Step 1: call_1 ran and was answered. Step 2: another call_1 waits (parked), never started.
        g.conversations.append(Message("m1", chat, Role.ASSISTANT, listOf(Part.ToolCall("call_1", "read_file", "{}")), 1_000))
        g.conversations.record(audit(chat, "call_1", ApprovalDecision.AUTO_ALLOWED, 1_100))
        g.conversations.append(Message("r1", chat, Role.TOOL, listOf(Part.ToolResult("call_1", "read_file", "ok")), 1_200))
        g.conversations.append(Message("m2", chat, Role.ASSISTANT, listOf(Part.ToolCall("call_1", "write_file", "{}")), 2_000))
        val history = g.conversations.history(chat)
        assertEquals(emptyMap(), g.conversations.auditedDangling(chat, history))

        // Once the later call has an entry of its own, that one counts.
        g.conversations.record(audit(chat, "call_1", ApprovalDecision.USER_APPROVED, 2_100))
        assertEquals(mapOf("call_1" to ApprovalDecision.USER_APPROVED), g.conversations.auditedDangling(chat, history))
    }

    @Test
    fun `a unique id's entry counts as before`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.conversations.create(null).id
        g.conversations.append(Message("m1", chat, Role.ASSISTANT, listOf(Part.ToolCall("toolu_1", "read_file", "{}")), 1_000))
        g.conversations.record(audit(chat, "toolu_1", ApprovalDecision.AUTO_ALLOWED, 1_100))
        assertEquals(mapOf("toolu_1" to ApprovalDecision.AUTO_ALLOWED), g.conversations.auditedDangling(chat, g.conversations.history(chat)))
    }
}
