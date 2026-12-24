package dev.locus.feature.chat

import dev.locus.core.agent.ParkedApprovals
import dev.locus.core.agent.TaskReceipts
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/** A parked task's receipt says "Waiting for your approval" only while that approval waits (docs/design/task-receipt.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class ParkedReceiptTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun write(id: String) = ScriptedProvider.toolCall(id, "write_file", """{"path":"$id.md","content":"hello"}""")

    private fun TestScope.graph() = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))

    private fun TestGraph.restart(scope: CoroutineScope) = AgentRunner(
        context, scope, access, conversations, settingsRepository, tools, library, onDevice, helper, reviewer, subagents,
        sentRequests, questions, usage, directory, receipts, projects, deferred, changes, proposals,
    )

    private fun TestScope.open(g: TestGraph, chat: String, runner: AgentRunner): ChatViewModel {
        val vm = host.add(ChatViewModel(chat, g.conversations, g.settingsRepository, g.directory, runner, g.browser, g.workspaceRepository, g.library, g.workspace, g.onDevice, g.sentRequests, g.sideQuestions, g.changes, g.compute, g.receipts))
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return vm
    }

    private suspend fun TestScope.parked(g: TestGraph, runner: AgentRunner): String {
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        runCurrent()
        runner.send(chat, "save a note")
        runner.states.first { it[chat]?.parked != null && it[chat]?.running == false }
        runCurrent()
        return chat
    }

    private fun TestScope.settle() {
        advanceTimeBy(1_000)
        runCurrent()
    }

    /** The receipts of tasks that parked, as the open chat has them. */
    private fun ChatViewModel.parkedReceipts(): List<TaskReceipt> =
        uiState.value.items.filterIsInstance<ChatItem.Receipt>().map { it.receipt }.filter { it.outcome == TaskOutcome.PARKED }

    private fun assertWaiting(r: TaskReceipt) = assertReads("Waiting for your approval", Tone.Caution, r)

    private fun assertCalm(r: TaskReceipt) = assertReads("Paused for your approval", Tone.Neutral, r)

    /** The line, the sheet's Outcome row, the shared text and core's own words all say [label]. */
    private fun assertReads(label: String, tone: Tone, r: TaskReceipt) {
        assertEquals(label, receiptOutcomeLabel(testResources, r))
        assertTrue(receiptSummary(testResources, r).startsWith(label))
        assertTrue(receiptOutcomeText(testResources, r).startsWith(label))
        assertTrue(receiptExportText(testResources, r).lineSequence().first().contains(label))
        assertTrue(TaskReceipts.exportText(r).contains(label))
        assertEquals(label, TaskReceipts.outcomeLabel(r))
        assertEquals(tone, receiptLineTone(r))
    }

    @Test
    fun `approved, the old receipt is calm while the one that waits now says so`() = runTest {
        val g = graph()
        g.script(write("k1"), write("k2"), ScriptedProvider.text("Saved both."))
        val chat = parked(g, g.runner)
        val vm = open(g, chat, g.runner)
        assertWaiting(vm.parkedReceipts().single())

        // The work goes on and parks on another call: two parked receipts under each other, as the owner saw.
        g.runner.answer("k1", true)
        g.runner.states.first { it[chat]?.parked?.callId == "k2" && it[chat]?.running == false }
        settle()
        val (first, second) = vm.parkedReceipts()
        assertCalm(first)
        assertWaiting(second)

        g.runner.answer("k2", true)
        g.runner.states.first { it[chat]?.running == false && it[chat]?.parked == null }
        settle()
        assertEquals(2, vm.parkedReceipts().size)
        vm.parkedReceipts().forEach(::assertCalm)
    }

    @Test
    fun `declined, it is calm`() = runTest {
        val g = graph()
        g.script(write("k1"), ScriptedProvider.text("Okay, I won't."))
        val chat = parked(g, g.runner)
        val vm = open(g, chat, g.runner)
        g.runner.answer("k1", false)
        g.runner.states.first { it[chat]?.running == false && it[chat]?.parked == null }
        settle()
        assertCalm(vm.parkedReceipts().single())
    }

    @Test
    fun `dismissed, it is calm`() = runTest {
        val g = graph()
        g.script(write("k1"))
        val chat = parked(g, g.runner)
        val vm = open(g, chat, g.runner)
        g.runner.dismissParked(chat)
        settle()
        assertCalm(vm.parkedReceipts().single())
    }

    @Test
    fun `expired, it is calm though the expired card still shows`() = runTest {
        val g = graph()
        g.script(write("k1"))
        val chat = parked(g, g.runner)
        val vm = open(g, chat, g.runner)
        advanceTimeBy(ParkedApprovals.EXPIRY_DAYS.days + 1.minutes)
        settle()
        assertEquals(true, g.runner.states.value.getValue(chat).parked?.expired)
        assertCalm(vm.parkedReceipts().single())
    }

    @Test
    fun `after a restart it waits again, and is calm once answered`() = runTest {
        val g = graph()
        g.script(write("k1"), ScriptedProvider.text("Saved."))
        val first = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val chat = parked(g, g.restart(first))
        first.cancel()
        runCurrent()

        val second = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val runner = g.restart(second)
        val vm = open(g, chat, runner)
        runner.states.first { it[chat]?.parked != null }
        settle()
        assertWaiting(vm.parkedReceipts().single())

        runner.answer("k1", true)
        runner.states.first { it[chat]?.running == false && it[chat]?.parked == null }
        settle()
        assertCalm(vm.parkedReceipts().single())
        second.cancel()
    }
}
