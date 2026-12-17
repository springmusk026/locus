package dev.locus.core.data.attention

import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.agent.WaitingKind
import dev.locus.core.data.agent.WaitingChats
import dev.locus.core.data.attention.AttentionFixtures.agentQuestion
import dev.locus.core.data.attention.AttentionFixtures.approval
import dev.locus.core.data.attention.AttentionFixtures.pause
import dev.locus.core.data.attention.AttentionFixtures.permission
import dev.locus.core.data.attention.AttentionFixtures.question
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** One "needs you" list for Locus's runs and the coding agents' chats (docs/design/needs-you.md, "One list"). */
class AttentionListTest {
    @Test
    fun `Locus's waits and the agents' asks are one list, keyed by chat`() {
        val items = attentionOf(
            mapOf(
                "a" to RunState(approvals = listOf(approval("a")), questions = listOf(question("a")), budgetPause = pause),
                "s" to RunState(scheduled = true, approvals = listOf(approval("s"))),
            ),
            mapOf(
                "x" to AgentAsks("Claude", permissions = listOf(permission(1), permission(2, kind = AcpToolKind.SWITCH_MODE)), questions = listOf(agentQuestion(1))),
                "y" to AgentAsks("Codex", signIn = true),
            ),
        )
        assertEquals(
            listOf("a:approval:a/call-a", "a:question:a/q-a", "a:budget", "x:permission:1", "x:permission:2", "x:elicitation:1", "y:sign-in"),
            items.map { it.key },
        )
        val plan = items.filterIsInstance<Attention.AgentPermission>().single { it.permission.id == 2L }
        assertTrue(plan.plan)
        assertEquals(listOf(WaitingKind.APPROVAL, WaitingKind.QUESTION, WaitingKind.BUDGET, WaitingKind.APPROVAL, WaitingKind.APPROVAL, WaitingKind.QUESTION, WaitingKind.SIGN_IN), items.map { it.kind })
        // Request ids are per session: two chats' request 1 are two items.
        val two = attentionOf(emptyMap(), mapOf("x" to AgentAsks("A", permissions = listOf(permission(1))), "z" to AgentAsks("B", permissions = listOf(permission(1)))))
        assertEquals(2, two.size)
    }

    @Test
    fun `an opened link no longer waits`() {
        val opened = agentQuestion(1).copy(opened = true)
        assertFalse(AgentAsks("A", questions = listOf(opened)).any)
        assertEquals(emptyList(), attentionOf(emptyMap(), mapOf("x" to AgentAsks("A", questions = listOf(opened)))))
    }

    @Test
    fun `an item keeps when it was first seen, oldest first`() {
        val a = Attention.AgentSignIn("x", "A")
        val b = Attention.Budget("c", pause)
        val first = trackAttention(emptyList(), listOf(a), at = 100)
        val second = trackAttention(first, listOf(b, a), at = 200)
        assertEquals(listOf(a.key to 100L, b.key to 200L), second.map { it.key to it.since })
        assertEquals(listOf(b.key), trackAttention(second, listOf(b), at = 300).map { it.key })
    }

    @Test
    fun `the banner counts a chat whose agent asks, by what it waits for most`() = runTest {
        val list = MutableStateFlow<List<Attention>>(emptyList())
        var now = 1_000L
        val waiting = WaitingChats.forAttention(list, backgroundScope) { now }
        runCurrent()
        list.value = attentionOf(emptyMap(), mapOf("x" to AgentAsks("A", signIn = true, permissions = listOf(permission(1))), "y" to AgentAsks("B", signIn = true)))
        runCurrent()
        assertEquals(mapOf("x" to WaitingKind.APPROVAL, "y" to WaitingKind.SIGN_IN), waiting.chats.value.associate { it.chatId to it.kind })
        now = 2_000L
        list.value = emptyList()
        runCurrent()
        assertEquals(emptyList(), waiting.chats.value)
    }

    @Test
    fun `Telegram offers an agent's permission with Allow once, and only in Locus when there's none`() {
        val ask = Attention.AgentPermission("chat-1", "Claude", permission(7))
        val request = AgentTelegram.request(ask)
        assertEquals("chat-1" to 7L, AgentTelegram.agentCall(request.callId))
        assertEquals(null, request.inAppOnly)
        assertEquals("once", AgentTelegram.option(ask, approve = true))
        assertEquals("no", AgentTelegram.option(ask, approve = false))
        // "Always" only: it changes what the agent may do from now on, so it's answered in Locus.
        val alwaysOnly = Attention.AgentPermission("chat-1", "Claude", permission(8, options = listOf(AttentionFixtures.always, AttentionFixtures.reject)))
        assertTrue(AgentTelegram.request(alwaysOnly).inAppOnly != null)
        assertEquals(null, AgentTelegram.option(alwaysOnly, approve = true))
        // Locus's own call ids are left alone; a chat id with colons survives.
        assertEquals(null, AgentTelegram.agentCall("call-1"))
        assertEquals("a:b" to 3L, AgentTelegram.agentCall(AgentTelegram.agentCallId("a:b", 3)))
    }
}
