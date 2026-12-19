package dev.locus.core.data.attention

import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.attention.AttentionFixtures.agentQuestion
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.LockSession
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A notification's answer checked again when it arrives (#686, docs/design/app-lock.md): Allow, Continue and a coding
 * agent's answers act only with the phone unlocked and Lock Locus's session open; otherwise nothing is answered and
 * Locus is opened instead. Deny and Stop always act.
 */
class NotificationAnswerGateTest {
    private val lockOff = AppLockStatus(AppLockSettings(enabled = false), available = true, session = LockSession())
    private val lockOn = AppLockSettings(enabled = true, lockAfterMinutes = 5)

    private val unlocked = UnlockState(deviceLocked = false, lock = lockOff, now = 0)
    private val deviceLocked = UnlockState(deviceLocked = true, lock = lockOff, now = 0)

    /** Lock Locus on, its session open: Locus left the screen at 0 and it's a minute later ("Lock after" is 5). */
    private val locusOpen = UnlockState(false, AppLockStatus(lockOn, available = true, session = LockSession(unlocked = true, awaySince = 0)), now = 60_000)

    /** Lock Locus on and locked. */
    private val locusLocked = UnlockState(false, AppLockStatus(lockOn, available = true, session = LockSession(unlocked = false)), now = 0)

    /** Still unlocked in memory, but away longer than "Lock after": Locus would ask if it came back now. */
    private val locusExpired = UnlockState(false, AppLockStatus(lockOn, available = true, session = LockSession(unlocked = true, awaySince = 0)), now = 6 * 60_000L)

    /** Lock Locus's settings not read yet. */
    private val lockUnknown = UnlockState(deviceLocked = false, lock = null, now = 0)

    private val refusing = listOf(deviceLocked, locusLocked, locusExpired, lockUnknown)
    private val allowing = listOf(unlocked, locusOpen)

    /** What a receiver did: the answers it sent and the requests it opened Locus for instead. */
    private class Calls {
        val answered = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val answer: (String, Boolean) -> Unit = { id, yes -> answered += "$id=$yes" }
        val openLocus: (String) -> Unit = { opened += it }
    }

    @Test
    fun `only the buttons that need the unlock are checked, and each needs both locks open`() {
        val checked = AskButton.entries.filter { it.needsUnlock }.toSet()
        assertEquals(setOf(AskButton.ALLOW, AskButton.CONTINUE, AskButton.AGENT_ANSWER), checked)
        for (button in AskButton.entries) {
            allowing.forEach { assertTrue(NotificationAnswerGate.allows(button, it), "$button with $it") }
            refusing.forEach { assertEquals(button !in checked, NotificationAnswerGate.allows(button, it), "$button with $it") }
        }
    }

    @Test
    fun `Allow while the phone is locked is refused, nothing is answered and Locus is opened for it`() {
        val calls = Calls()
        approvalFromNotification("call-1", approve = true, deviceLocked, calls.answer, calls.openLocus)
        assertEquals(emptyList(), calls.answered)
        assertEquals(listOf("call-1"), calls.opened)
    }

    @Test
    fun `Allow with the phone unlocked is answered, Lock Locus off or its session open`() {
        for (state in allowing) {
            val calls = Calls()
            approvalFromNotification("call-1", approve = true, state, calls.answer, calls.openLocus)
            assertEquals(listOf("call-1=true"), calls.answered, "$state")
            assertEquals(emptyList(), calls.opened)
        }
    }

    @Test
    fun `Allow with the phone unlocked but Lock Locus locked, or not read yet, is refused`() {
        for (state in listOf(locusLocked, locusExpired, lockUnknown)) {
            val calls = Calls()
            approvalFromNotification("call-1", approve = true, state, calls.answer, calls.openLocus)
            assertEquals(emptyList(), calls.answered, "$state")
            assertEquals(listOf("call-1"), calls.opened)
        }
    }

    @Test
    fun `Deny is answered in every state`() {
        for (state in allowing + refusing) {
            val calls = Calls()
            approvalFromNotification("call-1", approve = false, state, calls.answer, calls.openLocus)
            assertEquals(listOf("call-1=false"), calls.answered, "$state")
            assertEquals(emptyList(), calls.opened)
        }
    }

    @Test
    fun `Continue needs both locks open, Stop goes through in every state`() {
        for (state in refusing) {
            val calls = Calls()
            budgetFromNotification("chat-1", continueTask = true, state, calls.answer, calls.openLocus)
            budgetFromNotification("chat-1", continueTask = false, state, calls.answer, calls.openLocus)
            assertEquals(listOf("chat-1=false"), calls.answered, "$state")
            assertEquals(listOf("chat-1"), calls.opened, "$state")
        }
        for (state in allowing) {
            val calls = Calls()
            budgetFromNotification("chat-1", continueTask = true, state, calls.answer, calls.openLocus)
            budgetFromNotification("chat-1", continueTask = false, state, calls.answer, calls.openLocus)
            assertEquals(listOf("chat-1=true", "chat-1=false"), calls.answered, "$state")
            assertEquals(emptyList(), calls.opened)
        }
    }

    /** A coding agent's waiting requests: one permission and question 2 ([agentQuestion]), recording what's answered. */
    private class Target : AgentAskTarget {
        val answered = mutableListOf<String>()
        override fun answerPermission(chatId: String, id: Long, optionId: String): Boolean {
            answered += "permission $id $optionId"
            return true
        }
        override fun question(chatId: String, id: Long): ExternalQuestion? = agentQuestion(id).takeIf { id == 2L }
        override fun answerQuestion(chatId: String, id: Long, answer: AcpElicitAnswer): Boolean {
            answered += "question $id $answer"
            return true
        }
    }

    private val allow = AgentAskIntents.Answer.Permission("c1", 4, "once")
    private val reject = AgentAskIntents.Answer.Permission("c1", 4, "no")
    private val choice = AgentAskIntents.Answer.Choice("c1", 2, 0)
    private val reply = AgentAskIntents.Answer.Reply("c1", 2, "MySQL")

    /** What the agent-ask receiver does with [answer] ([kind]: its permission option's) in [state]. */
    private fun agentAsk(answer: AgentAskIntents.Answer, kind: AcpOptionKind?, state: UnlockState): Triple<List<String>, List<String>, List<String>> {
        val target = Target()
        val opened = mutableListOf<String>()
        val dismissed = mutableListOf<String>()
        agentAskFromNotification(answer, kind, state, target, openLocus = { opened += it }, dismiss = { dismissed += it })
        return Triple(target.answered, opened, dismissed)
    }

    @Test
    fun `a coding agent's Allow, choice and Reply are refused until both locks are open, its Reject never is`() {
        for (state in refusing) {
            for ((answer, kind) in listOf(allow to AcpOptionKind.ALLOW_ONCE, choice to null, reply to null)) {
                val (answered, opened, dismissed) = agentAsk(answer, kind, state)
                assertEquals(emptyList(), answered, "$answer with $state")
                assertEquals(listOf(answer.key), opened, "$answer with $state")
                assertEquals(emptyList(), dismissed)
            }
            val (answered, opened, _) = agentAsk(reject, AcpOptionKind.REJECT_ONCE, state)
            assertEquals(listOf("permission 4 no"), answered, "$state")
            assertEquals(emptyList(), opened)
        }
    }

    @Test
    fun `a coding agent's answers act with both locks open`() {
        for (state in allowing) {
            assertEquals(listOf("permission 4 once"), agentAsk(allow, AcpOptionKind.ALLOW_ONCE, state).first, "$state")
            assertEquals(listOf("permission 4 no"), agentAsk(reject, AcpOptionKind.REJECT_ONCE, state).first, "$state")
            assertEquals(1, agentAsk(choice, null, state).first.size, "$state")
            assertEquals(1, agentAsk(reply, null, state).first.size, "$state")
            assertEquals(emptyList(), agentAsk(allow, AcpOptionKind.ALLOW_ONCE, state).second)
        }
        // A question that no longer waits: nothing answered, its notification goes.
        val (answered, opened, dismissed) = agentAsk(AgentAskIntents.Answer.Choice("c1", 9, 0), null, unlocked)
        assertEquals(emptyList(), answered + opened)
        assertEquals(listOf("c1:elicitation:9"), dismissed)
    }

    @Test
    fun `a permission option that isn't reject once, or isn't found, counts as Allow`() {
        assertEquals(AskButton.DENY, reject.button(AcpOptionKind.REJECT_ONCE))
        for (kind in listOf(AcpOptionKind.ALLOW_ONCE, AcpOptionKind.ALLOW_ALWAYS, AcpOptionKind.REJECT_ALWAYS, null)) {
            assertEquals(AskButton.ALLOW, allow.button(kind), "$kind")
        }
        assertEquals(AskButton.AGENT_ANSWER, choice.button(null))
        assertEquals(AskButton.AGENT_ANSWER, reply.button(AcpOptionKind.REJECT_ONCE))
        assertFalse(NotificationAnswerGate.allows(allow.button(null), deviceLocked))
    }

    @Test
    fun `the notifications' buttons and the receivers use the same rule`() {
        assertEquals(AskButton.ALLOW, AskButton.approval(true))
        assertEquals(AskButton.DENY, AskButton.approval(false))
        assertEquals(AskButton.CONTINUE, AskButton.budget(true))
        assertEquals(AskButton.STOP, AskButton.budget(false))
        // The ones that ask for the unlock on the notification are the ones checked here.
        AskButton.entries.forEach { assertEquals(it.needsUnlock, it.unlock(AppLockSettings(enabled = false)), "$it") }
    }
}
