package dev.locus.core.data.tasks

import dev.locus.core.agent.Taint
import dev.locus.core.data.agent.BackgroundRun
import dev.locus.core.data.needsyou.ProposalOrigin
import dev.locus.core.model.AppSettings
import dev.locus.core.model.FollowUp
import dev.locus.core.model.FollowUpState
import dev.locus.core.model.FollowUps
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FollowUpRunTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun at(day: Int, hour: Int) = LocalDateTime.of(2026, 11, day, hour, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

    /** A chat with a follow-up set for 09:00 tomorrow; [answer] stands in for the model's run, null for the real one. */
    private inner class Fixture(val g: TestGraph, private val answer: (suspend () -> BackgroundRun)?) {
        var now = at(10, 15)
        var sent = 0
        lateinit var followUp: FollowUp

        private val run = FollowUpRun(
            g.followUps, g.conversations, g.proposals,
            { chat, notes, results, origin: ProposalOrigin ->
                sent++
                assertEquals(null, origin.taskId)
                answer?.invoke() ?: g.runner.runInBackground(chat, "", notes, origin, results)
            },
            { now }, { ZoneOffset.UTC },
        )

        suspend fun set() = apply {
            g.followUpClock = { now }
            val chat = g.conversations.create(null)
            followUp = g.followUps.add(chat.id, at(11, 9), "See if the parcel has arrived", "Look up the parcel.", listOf("web_read"))
            say("ask", Role.USER, Part.Text("Where is my parcel?"))
            say("call", Role.ASSISTANT, Part.ToolCall("t0", FollowUps.TOOL, "{}"))
            say("set", Role.TOOL, Part.ToolResult("t0", FollowUps.TOOL, "Set. ${FollowUps.idNote(followUp.id)}"))
            g.followUpWork.waiting.clear()
            now = at(11, 9)
        }

        suspend fun say(id: String, role: Role, part: Part) =
            g.conversations.append(Message("${followUp.conversationId}-$id", followUp.conversationId, role, listOf(part), now))

        /** The chat goes on from its first message, without the call that set the follow-up. */
        suspend fun goBack() {
            g.conversations.setActiveLeaf(followUp.conversationId, "${followUp.conversationId}-ask")
            say("other", Role.ASSISTANT, Part.Text("Nothing known yet."))
        }

        suspend fun go(hot: Boolean = false) = run.run(followUp.id, hot)
        val state get() = g.followUps.now.list.single().state
        val again get() = g.followUpWork.waiting[followUp.id]
    }

    private suspend fun TestScope.fixture(answer: (suspend () -> BackgroundRun)? = null) = Fixture(TestGraph(backgroundScope, settings), answer).set()

    private fun said(text: String) = BackgroundRun(text = text, error = null, outcome = TaskOutcome.DONE)

    @Test
    fun `it runs in its chat, as a message that holds none of the user's words`() = runTest {
        val f = fixture()
        f.g.script(ScriptedProvider.text("It arrived at 08:12."))
        val result = assertNotNull(f.go())
        assertEquals(TaskRunOutcome.DONE, result.outcome)
        assertEquals("It arrived at 08:12.", result.text)
        assertEquals(FollowUpState.DONE, f.state)
        val started = f.g.conversations.allMessages(f.followUp.conversationId).last { it.role == Role.USER }
        assertEquals("See if the parcel has arrived", FollowUps.reasonIn(started))
        assertEquals(setOf("web_read"), Taint.sourcesIn(listOf(started)), "its check was written after that page")
        assertTrue(started.parts.filterIsInstance<Part.Text>().none { it.text.startsWith("Look up") })
    }

    @Test
    fun `nothing new ends quietly`() = runTest {
        val f = fixture { said("Still on its way.\n${NoNews.MARKER}") }
        assertNull(f.go())
        assertEquals(FollowUpState.NO_NEWS, f.state)
    }

    @Test
    fun `a busy chat, a hot phone and the quiet hours put it off`() = runTest {
        val busy = fixture { BackgroundRun(text = null, error = BackgroundRun.BUSY, outcome = TaskOutcome.FAILED) }
        assertNull(busy.go())
        assertEquals(FollowUpState.WAITING, busy.state)
        assertEquals(15 * 60_000L, busy.again)

        val hot = fixture { said("x") }
        assertNull(hot.go(hot = true))
        assertEquals(0, hot.sent)
        assertEquals(15 * 60_000L, hot.again)

        val late = fixture { said("x") }
        late.now = at(11, 23)
        assertNull(late.go())
        assertEquals(0, late.sent)
        assertEquals(8 * 3_600_000L, late.again)
        assertEquals(FollowUpState.WAITING, late.state)
    }

    @Test
    fun `more than a day late it isn't run any more`() = runTest {
        val f = fixture { said("x") }
        f.now = at(12, 10)
        assertNull(f.go())
        assertEquals(0, f.sent)
        assertEquals(FollowUpState.MISSED, f.state)
    }

    @Test
    fun `cancelled, or its chat deleted, it doesn't run`() = runTest {
        val cancelled = fixture { said("x") }
        cancelled.g.followUps.cancel(cancelled.followUp.id)
        assertNull(cancelled.go())
        assertEquals(0, cancelled.sent)

        val deleted = fixture { said("x") }
        deleted.g.conversations.delete(deleted.followUp.conversationId)
        assertNull(deleted.go())
        assertEquals(0, deleted.sent)
        assertTrue(deleted.g.followUps.now.list.isEmpty())
    }

    @Test
    fun `a chat deleted while it runs has nothing to tell`() = runTest {
        lateinit var f: Fixture
        f = fixture {
            f.g.conversations.delete(f.followUp.conversationId)
            said("It arrived.")
        }
        assertNull(f.go())
        assertEquals(1, f.sent)
    }

    @Test
    fun `a chat that went back to before it was set skips it, and one that came back runs it`() = runTest {
        val back = fixture { said("It arrived.") }
        back.goBack()
        assertNull(back.go())
        assertEquals(0, back.sent)
        assertEquals(FollowUpState.SKIPPED, back.state)

        val again = fixture { said("It arrived.") }
        again.goBack()
        again.g.conversations.switchBranch(again.followUp.conversationId, "${again.followUp.conversationId}-set")
        assertNotNull(again.go())
    }

    @Test
    fun `due while the step that set it is still being stored, it waits a little`() = runTest {
        val f = Fixture(TestGraph(backgroundScope, settings)) { said("It arrived.") }
        f.g.followUpClock = { f.now }
        f.followUp = f.g.followUps.add(f.g.conversations.create(null).id, f.now + 1, "Look", "Look it up.")
        f.now += 2
        assertNull(f.go())
        assertEquals(FollowUpState.WAITING, f.state)
        assertEquals(15 * 60_000L, f.again)
    }

    @Test
    fun `one stopped half way is never sent again, and says so`() = runTest {
        val f = fixture { said("x") }
        f.g.followUps.move(f.followUp.id, FollowUpState.WAITING, FollowUpState.RUNNING)
        assertEquals(TaskRunOutcome.STOPPED, f.go()?.outcome)
        assertEquals(0, f.sent)
        assertEquals(FollowUpState.FAILED, f.state)
        assertNull(f.go())
    }

    @Test
    fun `a failed run is told`() = runTest {
        val f = fixture { BackgroundRun(text = null, error = "No connection", outcome = TaskOutcome.FAILED) }
        assertTrue("No connection" in f.go()!!.text)
        assertEquals(FollowUpState.FAILED, f.state)
    }

    @Test
    fun `the run can't set another`() = runTest {
        val f = fixture()
        f.g.script(
            ScriptedProvider.toolCall("t1", FollowUps.TOOL, """{"reason":"Again","check":"Look again.","at":"2026-11-12T09:00"}"""),
            ScriptedProvider.text("Nothing yet."),
        )
        f.go()
        assertEquals(1, f.g.followUps.now.list.size)
        val results = f.g.conversations.allMessages(f.followUp.conversationId).flatMap { it.toolResults }.filter { it.callId == "t1" }
        assertTrue(results.single().isError, results.toString())
    }
}
