package dev.locus.core.data.attention

import dev.locus.core.agent.ApprovalKeys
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A notification's answer checked again when it arrives (#686, docs/design/app-lock.md): Allow, Continue and a coding
 * agent's answers act only with the phone unlocked, the chat not locked and Lock Locus's session open; otherwise
 * nothing is answered and Locus is opened instead. Deny and Stop always act.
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

    /** Lock Locus off and the phone unlocked, but the request's chats are locked chats. */
    private val chatsLocked = UnlockState(false, lockOff.copy(settings = AppLockSettings(lockedChats = setOf(CHAT, "c1"))), now = 0)

    private val refusing = listOf(deviceLocked, locusLocked, locusExpired, lockUnknown, chatsLocked)
    private val allowing = listOf(unlocked, locusOpen)

    /**
     * The receiver's [AnswerCheck]: reads [states] in turn (the last one again once they run out), runs a re-check at
     * once and records its delay, and counts [finish] calls.
     */
    private class FakeCheck(vararg states: UnlockState) : AnswerCheck {
        private val queue = ArrayDeque(states.toList())
        val waits = mutableListOf<Long>()
        var finished = 0

        override fun read(): UnlockState = if (queue.size > 1) queue.removeFirst() else queue.first()

        override fun later(millis: Long, block: () -> Unit) {
            waits += millis
            block()
        }

        override fun finish() {
            finished++
        }
    }

    /** What a receiver did: the answers it sent and the requests it opened Locus for instead. */
    private class Calls {
        val answered = mutableListOf<String>()
        val opened = mutableListOf<String>()
    }

    /** ApprovalReceiver: Allow or Deny for approval [key], its chat from the key. */
    private fun approval(key: String, approve: Boolean, check: AnswerCheck, calls: Calls = Calls()): Calls = calls.also {
        gateNotificationAnswer(AskButton.approval(approve), approvalChat(key, listed = null), check, act = { it.answered += "$key=$approve" }, refuse = { it.opened += key })
    }

    /** BudgetReceiver: Continue or Stop for [chat]. */
    private fun budget(chat: String, continueTask: Boolean, check: AnswerCheck, calls: Calls) {
        gateNotificationAnswer(AskButton.budget(continueTask), chat, check, act = { calls.answered += "$chat=$continueTask" }, refuse = { calls.opened += chat })
    }

    @Test
    fun `only the buttons that need the unlock are checked, and each needs every lock open`() {
        val checked = AskButton.entries.filter { it.needsUnlock }.toSet()
        assertEquals(setOf(AskButton.ALLOW, AskButton.CONTINUE, AskButton.AGENT_ANSWER, AskButton.CHAT_REPLY), checked)
        for (button in AskButton.entries) {
            allowing.forEach { assertTrue(NotificationAnswerGate.allows(button, it, CHAT), "$button with $it") }
            refusing.forEach { assertEquals(button !in checked, NotificationAnswerGate.allows(button, it, CHAT), "$button with $it") }
        }
        // A phone that reads locked is checked again; every other refusal is final.
        assertEquals(NotificationAnswerGate.Decision.WAIT_FOR_DEVICE, NotificationAnswerGate.decide(AskButton.ALLOW, deviceLocked, CHAT))
        (refusing - deviceLocked).forEach { assertEquals(NotificationAnswerGate.Decision.REFUSE, NotificationAnswerGate.decide(AskButton.ALLOW, it, CHAT), "$it") }
        // Locked phone and a locked chat: final too.
        assertEquals(NotificationAnswerGate.Decision.REFUSE, NotificationAnswerGate.decide(AskButton.ALLOW, chatsLocked.copy(deviceLocked = true), CHAT))
        // A request whose chat isn't known counts as locked.
        assertFalse(NotificationAnswerGate.allows(AskButton.ALLOW, unlocked, chatId = null))
        assertTrue(NotificationAnswerGate.allows(AskButton.DENY, unlocked, chatId = null))
    }

    @Test
    fun `an approval's chat comes from its key, or for a bare call id from the waiting item`() {
        assertEquals(CHAT, approvalChat(KEY, listed = null))
        assertEquals(CHAT, approvalChat(KEY, listed = "other"))
        assertEquals("listed", approvalChat("call-1", listed = "listed"))
        assertNull(approvalChat("call-1", listed = null))
    }

    @Test
    fun `Allow while the phone stays locked is refused after the re-checks, nothing is answered and Locus is opened for it`() {
        val check = FakeCheck(deviceLocked)
        val calls = approval(KEY, approve = true, check)
        assertEquals(emptyList(), calls.answered)
        assertEquals(listOf(KEY), calls.opened)
        assertEquals(List(NotificationAnswerGate.RECHECKS) { NotificationAnswerGate.RECHECK_MS }, check.waits)
        assertEquals(1, check.finished)
    }

    @Test
    fun `Allow sent as the keyguard goes is answered once the phone reads unlocked`() {
        val check = FakeCheck(deviceLocked, deviceLocked, unlocked)
        val calls = approval(KEY, approve = true, check)
        assertEquals(listOf("$KEY=true"), calls.answered)
        assertEquals(emptyList(), calls.opened)
        assertEquals(2, check.waits.size)
        assertEquals(1, check.finished)
        // Unlocked, but Lock Locus locked meanwhile: refused at once, no more waiting.
        val relocked = FakeCheck(deviceLocked, locusLocked)
        assertEquals(listOf(KEY), approval(KEY, approve = true, relocked).opened)
        assertEquals(1, relocked.waits.size)
        assertEquals(1, relocked.finished)
    }

    @Test
    fun `Allow with the phone unlocked is answered, Lock Locus off or its session open`() {
        for (state in allowing) {
            val check = FakeCheck(state)
            val calls = approval(KEY, approve = true, check)
            assertEquals(listOf("$KEY=true"), calls.answered, "$state")
            assertEquals(emptyList(), calls.opened)
            assertEquals(emptyList(), check.waits)
            assertEquals(1, check.finished)
        }
    }

    @Test
    fun `Allow with the phone unlocked but Lock Locus locked, not read yet, or a locked chat, is refused at once`() {
        for (state in listOf(locusLocked, locusExpired, lockUnknown, chatsLocked)) {
            val check = FakeCheck(state)
            val calls = approval(KEY, approve = true, check)
            assertEquals(emptyList(), calls.answered, "$state")
            assertEquals(listOf(KEY), calls.opened)
            assertEquals(emptyList(), check.waits)
            assertEquals(1, check.finished)
        }
        // A bare call id names no chat: refused too.
        assertEquals(listOf("call-1"), approval("call-1", approve = true, FakeCheck(unlocked)).opened)
        // Another chat's approval is still answered.
        assertEquals(listOf("open/call-1=true"), approval("open/call-1", approve = true, FakeCheck(chatsLocked)).answered)
    }

    @Test
    fun `Deny is answered in every state, at once`() {
        for (state in allowing + refusing) {
            val check = FakeCheck(state)
            val calls = approval(KEY, approve = false, check)
            assertEquals(listOf("$KEY=false"), calls.answered, "$state")
            assertEquals(emptyList(), calls.opened)
            assertEquals(emptyList(), check.waits)
            assertEquals(1, check.finished)
        }
    }

    @Test
    fun `Continue needs every lock open, Stop goes through in every state`() {
        for (state in refusing) {
            val calls = Calls()
            budget(CHAT, continueTask = true, FakeCheck(state), calls)
            budget(CHAT, continueTask = false, FakeCheck(state), calls)
            assertEquals(listOf("$CHAT=false"), calls.answered, "$state")
            assertEquals(listOf(CHAT), calls.opened, "$state")
        }
        for (state in allowing) {
            val calls = Calls()
            budget(CHAT, continueTask = true, FakeCheck(state), calls)
            budget(CHAT, continueTask = false, FakeCheck(state), calls)
            assertEquals(listOf("$CHAT=true", "$CHAT=false"), calls.answered, "$state")
            assertEquals(emptyList(), calls.opened)
        }
        // Sent as the keyguard goes: answered once unlocked.
        val calls = Calls()
        budget(CHAT, continueTask = true, FakeCheck(deviceLocked, unlocked), calls)
        assertEquals(listOf("$CHAT=true"), calls.answered)
    }

    @Test
    fun `finish is called even when answering fails`() {
        val check = FakeCheck(unlocked)
        runCatching { gateNotificationAnswer(AskButton.ALLOW, CHAT, check, act = { error("boom") }, refuse = {}) }
        assertEquals(1, check.finished)
        // A re-check that can't be scheduled refuses at once.
        val broken = object : AnswerCheck {
            var finished = 0
            var refused = 0
            override fun read() = deviceLocked
            override fun later(millis: Long, block: () -> Unit) = error("no looper")
            override fun finish() {
                finished++
            }
        }
        gateNotificationAnswer(AskButton.ALLOW, CHAT, broken, act = { error("not answered") }, refuse = { broken.refused++ })
        assertEquals(1, broken.refused)
        assertEquals(1, broken.finished)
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

    /** What the agent-ask receiver does with [answer] ([kind]: its permission option's) in [state]: answered, opened, dismissed. */
    private fun agentAsk(answer: AgentAskIntents.Answer, kind: AcpOptionKind?, vararg state: UnlockState): Triple<List<String>, List<String>, List<String>> {
        val target = Target()
        val opened = mutableListOf<String>()
        val dismissed = mutableListOf<String>()
        val check = FakeCheck(*state)
        agentAskFromNotification(answer, kind, check, target, openLocus = { opened += it }, dismiss = { dismissed += it })
        assertEquals(1, check.finished)
        return Triple(target.answered, opened, dismissed)
    }

    @Test
    fun `a coding agent's Allow, choice and Reply are refused until every lock is open, its Reject never is`() {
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
        // Sent as the keyguard goes: answered once the phone reads unlocked.
        assertEquals(listOf("permission 4 once"), agentAsk(allow, AcpOptionKind.ALLOW_ONCE, deviceLocked, unlocked).first)
    }

    @Test
    fun `a coding agent's answers act with every lock open`() {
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
        assertFalse(NotificationAnswerGate.allows(allow.button(null), deviceLocked, "c1"))
    }

    @Test
    fun `the notifications' buttons and the receivers use the same rule`() {
        assertEquals(AskButton.ALLOW, AskButton.approval(true))
        assertEquals(AskButton.DENY, AskButton.approval(false))
        assertEquals(AskButton.CONTINUE, AskButton.budget(true))
        assertEquals(AskButton.STOP, AskButton.budget(false))
        // The ones that ask for the unlock on the notification are the ones checked here, and the ones not offered
        // with Lock Locus on.
        AskButton.entries.forEach { assertEquals(it.needsUnlock, it.unlock(AppLockSettings(enabled = false)), "$it") }
        AskButton.entries.forEach { assertEquals(!it.needsUnlock, it.offered(AppLockSettings(enabled = true), sdk = 31), "$it") }
    }

    private companion object {
        const val CHAT = "chat-1"
        val KEY = ApprovalKeys.of(CHAT, "call-1")
    }
}
