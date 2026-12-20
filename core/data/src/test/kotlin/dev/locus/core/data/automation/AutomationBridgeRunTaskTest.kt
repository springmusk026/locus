package dev.locus.core.data.automation

import dev.locus.core.data.repository.WorkflowRepository
import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.data.tasks.RunReport
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Another app's RUN_TASK is answered with the run it started, not with the task row (#673): a quiet run after an
 * unread result leaves the row as the older run wrote it.
 */
class AutomationBridgeRunTaskTest {
    private class Fixture(val graph: TestGraph, val bridge: AutomationBridge) {
        val reply = CompletableDeferred<AutomationResult>()

        suspend fun start() {
            assertIs<AutomationStart.Started>(bridge.start(AutomationRequest.RunTask("Weather", "r1"), Caller("com.example.auto", "Auto")) { reply.complete(it) })
        }

        suspend fun row() = graph.database.scheduledTaskDao.get(TASK)!!
    }

    private suspend fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope)
        // The last run failed a minute before the request, and the user hasn't seen it.
        val older = ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, NOW - 60_000, "old-chat", "Failed: the forecast site timed out")
        g.database.scheduledTaskDao.upsert(older.copy(lastOutcome = TaskRunOutcome.FAILED.name))
        val workflows = WorkflowRepository(g.home, g.helper, g.conversations, g.receipts, g.changes, g.settingsRepository, g.runner, g.tasks, g.io)
        val bridge = AutomationBridge(backgroundScope, g.conversations, g.settingsRepository, g.runner, workflows, g.tasks, g.projects)
        bridge.clock = { NOW }
        return Fixture(g, bridge)
    }

    @Test
    fun `a quiet run after an unread failure replies done, with this run's summary and chat`() = runTest {
        val f = fixture()
        f.start()
        // The run finds no news: the row keeps the unread failure.
        f.graph.tasks.recordRun(TASK, "new-chat", "Dry all week.", TaskRunOutcome.DONE, noNews = true)
        assertEquals(TaskRunOutcome.FAILED.name, f.row().lastOutcome)
        assertEquals("old-chat", f.row().lastConversationId)
        f.graph.taskWork.setRunNow(TASK, RunNowStatus.DONE, RunReport(TaskRunOutcome.DONE, "Dry all week.", noNews = true, conversationId = "new-chat"))

        assertEquals(AutomationResult(AutomationContract.Status.DONE, text = "Dry all week.", chatId = "new-chat", requestId = "r1"), f.reply.await())
    }

    @Test
    fun `a run that fails replies with its own error and chat`() = runTest {
        val f = fixture()
        f.start()
        f.graph.taskWork.setRunNow(TASK, RunNowStatus.FAILED, RunReport(TaskRunOutcome.FAILED, "Failed: no provider", noNews = false, conversationId = "new-chat"))

        assertEquals(AutomationResult(AutomationContract.Status.FAILED, error = "Failed: no provider", chatId = "new-chat", requestId = "r1"), f.reply.await())
    }

    @Test
    fun `a run cancelled before it started doesn't reply with the older run's error or chat`() = runTest {
        val f = fixture()
        f.start()
        // Turned off while it waited: the worker never ran, so there is no report, and the row is the older run's.
        f.graph.taskWork.setRunNow(TASK, RunNowStatus.FAILED)

        assertEquals(AutomationResult(AutomationContract.Status.FAILED, error = "The task didn't run.", requestId = "r1"), f.reply.await())
    }

    @Test
    fun `a run cancelled after it started replies with the stop it recorded on the row`() = runTest {
        val f = fixture()
        f.start()
        f.graph.tasks.recordRun(TASK, "new-chat", "Stopped: the task was turned off.", TaskRunOutcome.STOPPED)
        f.graph.taskWork.setRunNow(TASK, RunNowStatus.FAILED)

        assertEquals(AutomationResult(AutomationContract.Status.FAILED, error = "Stopped: the task was turned off.", chatId = "new-chat", requestId = "r1"), f.reply.await())
    }

    @Test
    fun `a run whose enqueue failed says it didn't run, even when a scheduled run wrote the row meanwhile`() = runTest {
        val f = fixture()
        f.graph.taskWork.enqueueFails = true
        // The schedule's own run ends after the request.
        f.graph.tasks.recordRun(TASK, "scheduled-chat", "Rain at 3 pm.", TaskRunOutcome.DONE)
        f.start()

        assertEquals(AutomationResult(AutomationContract.Status.FAILED, error = "The task didn't run.", requestId = "r1"), f.reply.await())
    }

    @Test
    fun `a run skipped because another was going doesn't reply with that row's result`() = runTest {
        val f = fixture()
        f.start()
        f.graph.taskWork.setRunNow(TASK, RunNowStatus.SKIPPED)

        assertEquals(AutomationResult(AutomationContract.Status.FAILED, error = AutomationBridge.SKIPPED_TASK, requestId = "r1"), f.reply.await())
    }

    private companion object {
        const val TASK = "t-weather"
        const val NOW = 1_000_000L
    }
}
