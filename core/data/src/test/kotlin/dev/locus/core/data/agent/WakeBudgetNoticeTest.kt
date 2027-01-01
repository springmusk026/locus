package dev.locus.core.data.agent

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The wake-budget notice on a chat's state ([AgentRunner.noteWakeBudgetSpent] and [AgentRunner.clearWakeBudgetNotice] apply these to every chat). */
class WakeBudgetNoticeTest {
    @Test
    fun `a running chat without a notice gets it, and applying it again changes nothing`() {
        val running = RunState(running = true)
        val noted = running.withWakeBudgetNotice()
        assertEquals(RunNote.WakeBudgetSpent(), noted.noticeNote)
        assertEquals(RunNote.WakeBudgetSpent().english, noted.notice)
        assertEquals(noted, noted.withWakeBudgetNotice())
    }

    @Test
    fun `a chat that isn't running or has a notice of its own is left alone`() {
        val idle = RunState(running = false)
        assertSame(idle, idle.withWakeBudgetNotice())
        val other = RunState(running = true).withNotice(RunNote.ToolGone)
        assertSame(other, other.withWakeBudgetNotice())
    }

    @Test
    fun `a chat whose run ended while its helpers go on has it too`() {
        val helpers = RunState(running = false, helpers = 2)
        assertEquals(RunNote.WakeBudgetSpent(), helpers.withWakeBudgetNotice().noticeNote)
        assertNull(helpers.withWakeBudgetNotice().copy(helpers = 0).withWakeBudgetNotice().noticeNote)
    }

    @Test
    fun `only the wake budget notice is cleared`() {
        val noted = RunState(running = true).withWakeBudgetNotice()
        val cleared = noted.withoutWakeBudgetNotice()
        assertNull(cleared.notice)
        assertNull(cleared.noticeNote)
        val other = RunState(running = true).withNotice(RunNote.ToolGone)
        assertSame(other, other.withoutWakeBudgetNotice())
    }

    @Test
    fun `a chat whose run ended loses the notice when the budget is noted again, and keeps any other (#711)`() {
        val ended = RunState(running = true).withWakeBudgetNotice().copy(running = false)
        val noted = ended.withWakeBudgetNotice()
        assertNull(noted.notice)
        assertNull(noted.noticeNote)
        val done = RunState(running = false).withNotice(RunNote.PlanRunDone("a", "b"))
        assertSame(done, done.withWakeBudgetNotice())
    }

    @Test
    fun `a scheduled run's chat doesn't get the notice, it isn't under the run lock (#717)`() {
        val scheduled = RunState(running = true, scheduled = true)
        assertSame(scheduled, scheduled.withWakeBudgetNotice())
        val user = RunState(running = true)
        assertEquals(RunNote.WakeBudgetSpent(), user.withWakeBudgetNotice().noticeNote)
    }
}
