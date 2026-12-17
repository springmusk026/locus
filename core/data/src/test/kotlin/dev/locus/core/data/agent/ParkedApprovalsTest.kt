package dev.locus.core.data.agent

import dev.locus.core.agent.DenyReason
import dev.locus.core.agent.ParkedApprovals
import dev.locus.core.data.attention.Attention
import dev.locus.core.data.attention.attentionOf
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Parked approvals through the runner (docs/design/approvals-waiting.md, "Parked approvals"): an approval nobody
 * answers parks its run instead of being denied after 30 minutes. The service and wake lock let go, the card stays
 * (chat, Needs you, one notification, Telegram), and the answer, hours or a restart later, resumes the run exactly
 * where it stopped. Expiry after 7 days is a state of its own, and dismissing never runs the call.
 */
class ParkedApprovalsTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private val write = ScriptedProvider.toolCall("k1", "write_file", """{"path":"notes.md","content":"hello"}""")

    private fun TestScope.graph() = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))

    private fun TestGraph.chatRequests() = synchronized(requests) { requests.count { it.url.host == "llm.test" } }

    private fun TestGraph.written(): File = File(workspace.base, "notes.md")

    /** A new runner over the same storage, as after the process died: what [old]'s scope ran is gone. */
    private fun TestGraph.restart(scope: CoroutineScope) = AgentRunner(
        context, scope, access, conversations, settingsRepository, tools, library, onDevice, helper, reviewer, subagents,
        sentRequests, questions, usage, directory, receipts, projects, deferred, changes, proposals,
    )

    /** Sends a message whose write_file nobody answers, until the run has parked. */
    private suspend fun TestScope.parked(g: TestGraph, runner: AgentRunner = g.runner): String {
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        runCurrent()
        runner.send(chat, "save a note")
        runner.states.first { it[chat]?.parked != null && it[chat]?.running == false }
        runCurrent()
        return chat
    }

    private suspend fun idle(runner: AgentRunner, chat: String) = runner.states.first { it[chat]?.running == false && it[chat]?.parked == null }

    @Test
    fun `an unanswered approval parks the run instead of denying it, and lets the phone sleep`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("Saved."))
        val runner = g.runner
        val chat = parked(g)

        val state = runner.states.value.getValue(chat)
        assertFalse(state.running)
        assertEquals("k1", state.parked?.callId)
        // The card stays where the user looks: the chat, Needs you and Telegram read the same list.
        assertEquals(listOf("k1"), runner.pendingApprovals.map { it.callId })
        val attention = attentionOf(runner.states.value, emptyMap()).filterIsInstance<Attention.Approval>().single()
        assertTrue(attention.parked && attention.quiet, "its notification never sounds again")
        // Nothing runs: no service, no wake lock, nothing written, nobody asked the model again.
        assertEquals(0, runner.activeCount)
        assertFalse(runNeedsCpu(runner.activeCount, 0, runner.states.value.values))
        assertFalse(g.written().exists())
        assertEquals(1, g.chatRequests())
        // The transcript ends on the call, unanswered; the receipt says what happened.
        assertEquals(Role.ASSISTANT, g.conversations.history(chat).last().role)
        assertEquals("parked", g.database.taskRunRows.single().outcome)
        // Saved for a restart.
        assertTrue(File(g.context.noBackupFilesDir, "parked/$chat.json").isFile)
    }

    @Test
    fun `approving hours later resumes the run exactly where it stopped`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("Saved."))
        val runner = g.runner
        val chat = parked(g)
        advanceTimeBy(3.hours)

        runner.answer("k1", true)
        idle(runner, chat)

        assertEquals("hello", g.written().readText())
        val history = g.conversations.history(chat)
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT), history.map { it.role })
        assertEquals("k1", history[2].toolResults.single().callId)
        assertEquals("Saved.", history.last().text)
        assertEquals(2, g.chatRequests())
        assertTrue(runner.pendingApprovals.isEmpty())
        assertFalse(File(g.context.noBackupFilesDir, "parked/$chat.json").exists())
        // Two receipts: the part that parked, and the part the answer resumed.
        assertEquals(listOf("parked", "done"), g.database.taskRunRows.sortedBy { it.startedAt }.map { it.outcome })
    }

    @Test
    fun `answering twice, from the chat and a notification, runs the call once`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("Saved."))
        val runner = g.runner
        val chat = parked(g)

        runner.answer("k1", true)
        runner.answer("k1", true)
        runner.answer("k1", false)
        idle(runner, chat)
        runCurrent()

        assertEquals(1, g.conversations.history(chat).count { m -> m.toolResults.any { it.callId == "k1" } })
        assertEquals(2, g.chatRequests())
        assertEquals("hello", g.written().readText())
    }

    @Test
    fun `denying after it parked runs nothing and tells the model`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("Okay, I won't."))
        val runner = g.runner
        val chat = parked(g)

        runner.answer("k1", false)
        idle(runner, chat)

        assertFalse(g.written().exists())
        val result = g.conversations.history(chat).first { it.role == Role.TOOL }.toolResults.single()
        assertEquals(DenyReason.DECLINED, result.content)
        assertEquals("Okay, I won't.", g.conversations.history(chat).last().text)
    }

    @Test
    fun `a denial with a reason after it parked reaches the model`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("I'll put it in drafts."))
        val runner = g.runner
        val chat = parked(g)

        runner.denyWithReason("k1", "Put it in drafts instead")
        idle(runner, chat)

        assertFalse(g.written().exists())
        assertTrue("Put it in drafts instead" in g.conversations.history(chat).first { it.role == Role.TOOL }.toolResults.single().content)
    }

    @Test
    fun `a parked approval survives the process dying and resumes from the new one`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("Saved."))
        val first = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val chat = parked(g, g.restart(first))
        // Killed: everything the old process held in memory is gone.
        first.cancel()
        runCurrent()

        val second = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val runner = g.restart(second)
        runner.states.first { it[chat]?.parked != null }
        runCurrent()

        // Startup recovery left the parked call alone: no "Locus was closed" result, no Continue.
        assertEquals(Role.ASSISTANT, g.conversations.history(chat).last().role)
        val state = runner.states.value.getValue(chat)
        assertFalse(state.interrupted)
        assertEquals(listOf("k1"), runner.pendingApprovals.map { it.callId })
        assertEquals(0, runner.activeCount)

        runner.answer("k1", true)
        idle(runner, chat)
        assertEquals("hello", g.written().readText())
        assertEquals("Saved.", g.conversations.history(chat).last().text)
        second.cancel()
    }

    @Test
    fun `an answer that arrives while Locus starts waits for the parked card to come back`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("Saved."))
        val first = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val chat = parked(g, g.restart(first))
        first.cancel()

        val second = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val runner = g.restart(second)
        // A notification's Allow woke the process: the runner hasn't restored anything yet.
        runner.answer("k1", true)
        idle(runner, chat)
        assertEquals("hello", g.written().readText())
        second.cancel()
    }

    @Test
    fun `after 7 days unanswered it expires with a state of its own, and never runs`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("unused"))
        val runner = g.runner
        val chat = parked(g)

        advanceTimeBy(ParkedApprovals.EXPIRY_DAYS.days + 1.minutes)
        runCurrent()

        val state = runner.states.value.getValue(chat)
        assertEquals(true, state.parked?.expired)
        assertTrue(runner.pendingApprovals.isEmpty(), "nothing left to answer")
        assertFalse(g.written().exists())
        assertEquals(1, g.chatRequests(), "the model isn't asked again on its own")
        val result = g.conversations.history(chat).last().toolResults.single()
        assertEquals(ParkedApprovals.EXPIRED, result.content)
        // An answer now does nothing.
        runner.answer("k1", true)
        runCurrent()
        assertFalse(g.written().exists())

        runner.dismissParked(chat)
        assertNull(runner.states.value.getValue(chat).parked)
        assertFalse(File(g.context.noBackupFilesDir, "parked/$chat.json").exists())
    }

    @Test
    fun `an expired card comes back after a restart, without offering Continue`() = runTest {
        val g = graph()
        g.script(write)
        val first = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val old = g.restart(first)
        val chat = parked(g, old)
        advanceTimeBy(ParkedApprovals.EXPIRY_DAYS.days + 1.minutes)
        runCurrent()
        first.cancel()

        val second = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val runner = g.restart(second)
        val state = runner.states.first { it[chat]?.parked != null }.getValue(chat)
        assertEquals(true, state.parked?.expired)
        assertFalse(state.interrupted)
        second.cancel()
    }

    @Test
    fun `dismissing runs nothing and the task stays ended`() = runTest {
        val g = graph()
        g.script(write)
        val runner = g.runner
        val chat = parked(g)

        runner.dismissParked(chat)
        runner.states.first { it[chat]?.parked == null }
        runCurrent()

        assertFalse(g.written().exists())
        assertEquals(1, g.chatRequests())
        assertEquals(ParkedApprovals.DISMISSED, g.conversations.history(chat).last().toolResults.single().content)
        assertTrue(runner.pendingApprovals.isEmpty())
        assertEquals(0, runner.activeCount)
    }

    @Test
    fun `a message sent while parked waits for the answer, then goes`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("Saved."), ScriptedProvider.text("And the title too."))
        val runner = g.runner
        val chat = parked(g)

        runner.send(chat, "also add a title")
        runCurrent()
        assertEquals(1, g.chatRequests(), "nothing starts on the unanswered call")
        assertEquals(1, runner.states.value.getValue(chat).queued.size)

        runner.answer("k1", true)
        runner.states.first { it[chat]?.running == false && it[chat]?.parked == null && it[chat]?.queued.isNullOrEmpty() }
        runCurrent()
        val roles = g.conversations.history(chat).map { it.role }
        // The result follows its call; the queued message comes after it (taken at the resumed run's step boundary),
        // and the model answers it.
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL), roles.take(3))
        assertTrue(roles.lastIndexOf(Role.USER) > 2, roles.toString())
        assertEquals(Role.ASSISTANT, roles.last())
        assertEquals("hello", g.written().readText())
    }

    @Test
    fun `a scheduled run isn't held up by a parked chat`() = runTest {
        val g = graph()
        g.script(write, ScriptedProvider.text("Nothing new today."))
        val runner = g.runner
        parked(g)

        // Scheduled runs never ask (their writes become proposals), and each runs in its own new chat.
        val other = g.conversations.create(ScriptedProvider.config.id).id
        val run = runner.runInBackground(other, "check the news")
        assertEquals(dev.locus.core.model.TaskOutcome.DONE, run.outcome)
        assertEquals("Nothing new today.", run.answer)
    }

    @Test
    fun `deleting the chat drops its parked approval`() = runTest {
        val g = graph()
        g.script(write)
        val runner = g.runner
        val chat = parked(g)

        runner.forget(chat)
        runCurrent()

        assertTrue(runner.pendingApprovals.isEmpty())
        assertFalse(File(g.context.noBackupFilesDir, "parked/$chat.json").exists())
        assertEquals(0, runner.activeCount)
    }
}
