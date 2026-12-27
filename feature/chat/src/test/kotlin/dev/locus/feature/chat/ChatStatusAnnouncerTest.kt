package dev.locus.feature.chat

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the open chat tells TalkBack, and when (#664): discrete run events only, each once, never the state it opened in. */
class ChatStatusAnnouncerTest {

    private val idle = ChatRunMoment(running = false, replyKey = "a1")
    private val running = idle.copy(running = true)

    private fun announcer(first: ChatRunMoment = idle) = ChatStatusAnnouncer().also { assertNull(it.next(first), "the first moment is not news") }

    @Test
    fun `a run that ends with a new reply says Reply ready`() {
        val a = announcer()
        assertNull(a.next(running))
        assertEquals(ChatStatus.ReplyReady, a.next(idle.copy(replyKey = "a2")))
    }

    @Test
    fun `the saved reply arriving a moment after the run ended still says Reply ready, once`() {
        val a = announcer()
        a.next(running)
        assertNull(a.next(idle, now = 1_000), "the run ended but the reply isn't in the transcript yet")
        assertEquals(ChatStatus.ReplyReady, a.next(idle.copy(replyKey = "a2"), now = 1_400))
        assertNull(a.next(idle.copy(replyKey = "a2", error = null)))
    }

    @Test
    fun `streaming and progress don't announce`() {
        val a = announcer()
        a.next(running)
        // What changes while a reply streams: nothing the moment holds; the same moment again is no news.
        repeat(5) { assertNull(a.next(running)) }
    }

    @Test
    fun `a model that stays silent is said once each time, and its first token isn't news`() {
        val a = announcer(running)
        val silent = running.copy(modelSilent = true)
        assertEquals(ChatStatus.ModelSilent, a.next(silent))
        assertNull(a.next(silent))
        assertNull(a.next(running))
        assertEquals(ChatStatus.ModelSilent, a.next(silent), "the next step's reply")
        val rotated = ChatStatusAnnouncer().also { it.restore(a.save()) }
        assertNull(rotated.next(silent), "a rotation isn't news")
    }

    @Test
    fun `opening a chat that waits on an approval, a question, a budget pause or an error says nothing`() {
        val open = idle.copy(approvalKey = "c/t1", approvalSummary = "Run: npm test", questionKey = "c/q1", budgetPaused = true, error = "No key")
        val a = announcer(open)
        assertNull(a.next(open))
    }

    @Test
    fun `a second reply is announced again`() {
        val a = announcer()
        a.next(running)
        assertEquals(ChatStatus.ReplyReady, a.next(idle.copy(replyKey = "a2")))
        a.next(running.copy(replyKey = "a2"))
        assertEquals(ChatStatus.ReplyReady, a.next(idle.copy(replyKey = "a3")))
    }

    @Test
    fun `a run that ends without a new reply says nothing`() {
        val a = announcer()
        a.next(running)
        assertNull(a.next(idle))
        // Later, a transcript change that isn't a run ending (a branch switch) isn't a reply.
        assertNull(a.next(idle.copy(replyKey = "b1"), now = REPLY_WAIT_MS + 1))
    }

    @Test
    fun `a new approval is announced with its summary, the same key only once`() {
        val a = announcer(running)
        val asking = running.copy(approvalKey = "c/t1", approvalSummary = "Run: npm test")
        assertEquals(ChatStatus.NeedsApproval("Run: npm test"), a.next(asking))
        assertNull(a.next(asking))
        assertNull(a.next(running), "answered")
        assertNull(a.next(asking), "the same request back (parked, then shown again) isn't news")
        assertEquals(ChatStatus.NeedsApproval("Write: a.txt"), a.next(running.copy(approvalKey = "c/t2", approvalSummary = "Write: a.txt")))
    }

    @Test
    fun `a new question is announced once`() {
        val a = announcer(running)
        assertEquals(ChatStatus.Question, a.next(running.copy(questionKey = "c/q1")))
        assertNull(a.next(running.copy(questionKey = "c/q1")))
        assertEquals(ChatStatus.Question, a.next(running.copy(questionKey = "c/q2")))
    }

    @Test
    fun `a failed run says why, and no Reply ready after it`() {
        val a = announcer()
        a.next(running)
        assertEquals(ChatStatus.Failed("Couldn't reach the provider."), a.next(idle.copy(error = "Couldn't reach the provider.")))
        assertNull(a.next(idle.copy(error = "Couldn't reach the provider.", replyKey = "a2")))
    }

    @Test
    fun `a budget pause is announced when it starts`() {
        val a = announcer(running)
        assertEquals(ChatStatus.BudgetPaused, a.next(running.copy(budgetPaused = true)))
        assertNull(a.next(running.copy(budgetPaused = true)))
        a.next(running)
        assertEquals(ChatStatus.BudgetPaused, a.next(running.copy(budgetPaused = true)), "a second pause later in the task")
    }

    @Test
    fun `Stop says Stopped, not Reply ready`() {
        val a = announcer()
        a.next(running)
        a.userStopped()
        assertEquals(ChatStatus.Stopped, a.next(idle.copy(replyKey = "a2")))
        assertNull(a.next(idle.copy(replyKey = "a2")))
        // The next run that finishes says Reply ready again.
        a.next(running.copy(replyKey = "a2"))
        assertEquals(ChatStatus.ReplyReady, a.next(idle.copy(replyKey = "a3")))
    }

    @Test
    fun `Stop with nothing running is not remembered for the next run`() {
        val a = announcer()
        a.userStopped()
        a.next(running)
        assertEquals(ChatStatus.ReplyReady, a.next(idle.copy(replyKey = "a2")))
    }

    @Test
    fun `a long reason is cut to one short line`() {
        val reason = "Couldn't reach the provider. " + "x".repeat(400) + "\nSecond line"
        val failed = ChatStatusAnnouncer().also { it.next(running) }.next(idle.copy(error = reason)) as ChatStatus.Failed
        assertEquals(STATUS_REASON_CHARS, failed.reason.length)
        assertEquals('…', failed.reason.last())
        assertEquals(ChatStatus.Failed("Network down"), ChatStatusAnnouncer().also { it.next(running) }.next(idle.copy(error = "Network down\n\nDetails")))
    }

    @Test
    fun `an error set while running, then the run ending, says Run failed and never Reply ready`() {
        val a = announcer()
        a.next(running)
        // An interim line ("Let me check…") is saved before the call fails: the transcript's last reply changed.
        assertNull(a.next(running.copy(replyKey = "a2")))
        assertEquals(ChatStatus.Failed("No connection"), a.next(running.copy(replyKey = "a2", error = "No connection")))
        assertNull(a.next(idle.copy(replyKey = "a2", error = "No connection")), "the run ending a moment later")
        assertNull(a.next(idle.copy(replyKey = "a2")), "the error dismissed")
    }

    @Test
    fun `an error during the run that's gone by its end still rules out Reply ready`() {
        val a = announcer()
        a.next(running)
        a.next(running.copy(error = "Provider busy"))
        assertNull(a.next(running.copy(replyKey = "a2")))
        assertNull(a.next(idle.copy(replyKey = "a2")))
        // The next run starts clean.
        a.next(running.copy(replyKey = "a2"))
        assertEquals(ChatStatus.ReplyReady, a.next(idle.copy(replyKey = "a3")))
    }

    @Test
    fun `Stop, then the saved interim reply arriving later, says Stopped only`() {
        val a = announcer()
        a.next(running)
        a.userStopped()
        assertEquals(ChatStatus.Stopped, a.next(idle))
        assertNull(a.next(idle.copy(replyKey = "a2"), now = 300))
    }

    @Test
    fun `a run that ends waiting on an approval, a question or a budget pause doesn't say Reply ready`() {
        for (waiting in listOf(idle.copy(approvalKey = "c/t9", approvalSummary = "Run: ls"), idle.copy(questionKey = "c/q9"), idle.copy(budgetPaused = true))) {
            val a = announcer()
            a.next(running)
            a.next(running.copy(replyKey = "a2", approvalKey = waiting.approvalKey, approvalSummary = waiting.approvalSummary, questionKey = waiting.questionKey, budgetPaused = waiting.budgetPaused))
            assertNull(a.next(waiting.copy(replyKey = "a2")), "$waiting")
            assertNull(a.next(idle.copy(replyKey = "a2")), "$waiting answered after the run ended")
        }
    }
}
