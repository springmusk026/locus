package dev.locus.core.data.tasks

import androidx.work.WorkInfo
import dev.locus.core.data.automation.AutomationBridge
import dev.locus.core.data.automation.AutomationContract
import dev.locus.core.data.automation.AutomationRequest
import dev.locus.core.data.automation.AutomationResult
import dev.locus.core.data.automation.Caller
import dev.locus.core.data.repository.WorkflowRepository
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A Run now that Android stopped and WorkManager ran again under the same work id is answered with what that run
 * recorded, never as "another run was still going" (#673 review). From the run through the worker's output to the
 * reply another app gets.
 */
class RunNowRetryTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val run: ScheduledRun, val bridge: AutomationBridge) {
        val asked = CompletableDeferred<Unit>()
        var release: CompletableDeferred<Unit>? = null
        val reports = mutableListOf<RunReport>()
        val reply = CompletableDeferred<AutomationResult>()

        suspend fun task() = graph.database.scheduledTaskDao.get(TASK)!!

        suspend fun go(reason: Int = WorkInfo.STOP_REASON_UNKNOWN) =
            run.run(TASK, "w1", runNow = true, stopReason = { reason }, notify = { _, _, _ -> }, report = { reports += it })

        suspend fun request() {
            bridge.start(AutomationRequest.RunTask("Weather", "r1"), Caller("com.example.auto", "Auto")) { reply.complete(it) }
        }

        /** The worker returns [result] with what the run reported; WorkManager ends the work that way and the bridge replies. */
        suspend fun workerEnds(result: ScheduledRun.Result): AutomationResult {
            val (succeeded, output) = workerOutput(result, reports.lastOrNull())
            val end = runNowState(if (succeeded) WorkInfo.State.SUCCEEDED else WorkInfo.State.FAILED, output)!!
            graph.taskWork.setRunNow(TASK, end.status, end.report)
            return reply.await()
        }
    }

    private suspend fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, settings)
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, null, null, null))
        val workflows = WorkflowRepository(g.home, g.helper, g.conversations, g.receipts, g.changes, g.settingsRepository, g.runner, g.tasks, g.io)
        val f = Fixture(g, ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets), AutomationBridge(backgroundScope, g.conversations, g.settingsRepository, g.runner, workflows, g.tasks, g.projects))
        g.http = { request ->
            if (request.url.host == "llm.test") {
                f.asked.complete(Unit)
                f.release?.await()
                respond(ScriptedProvider.text("No rain today."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        return f
    }

    @Test
    fun `stopped by Android before it recorded anything, the retry replies with the stop, not as busy`() = runTest {
        val f = fixture()
        f.request()
        f.release = CompletableDeferred()
        val first = async { runCatching { f.go(WorkInfo.STOP_REASON_QUOTA) } }
        f.asked.await()
        first.cancel()
        first.join()
        val stopped = f.task()
        f.release!!.complete(Unit)

        // WorkManager runs the same work again: it finds its own marker and sends nothing.
        assertEquals(ScheduledRun.Result.SKIPPED, f.go())
        assertEquals(RunReport(TaskRunOutcome.STOPPED, stopped.lastSummary!!, noNews = false, conversationId = stopped.lastConversationId!!), f.reports.single())
        val reply = f.workerEnds(ScheduledRun.Result.SKIPPED)
        assertEquals(AutomationContract.Status.FAILED, reply.status)
        assertTrue(reply.error!!.startsWith("Stopped by Android (background work quota used up)"), reply.error)
        assertEquals(stopped.lastConversationId, reply.chatId)
    }

    @Test
    fun `stopped by Android after it recorded its answer, the retry replies done with that answer`() = runTest {
        val f = fixture()
        f.request()
        f.graph.secrets.put(dev.locus.core.datastore.SecretStore.connectorSecret(dev.locus.core.agent.integrations.Integrations.ntfy.secret), "https://ntfy.example/results_4f9a")
        val sending = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val llm = f.graph.http
        f.graph.http = { request ->
            if (request.url.host == "ntfy.example") {
                sending.complete(Unit)
                never.await()
            }
            llm(request)
        }
        // Stopped while its result goes to other devices: the run is recorded as done.
        val first = async { runCatching { f.go(WorkInfo.STOP_REASON_QUOTA) } }
        sending.await()
        first.cancel()
        first.join()
        never.complete(Unit)
        val chat = f.task().lastConversationId!!
        f.reports.clear()

        assertEquals(ScheduledRun.Result.SKIPPED, f.go())
        assertEquals(RunReport(TaskRunOutcome.DONE, "No rain today.", noNews = false, conversationId = chat), f.reports.single())
        assertEquals(AutomationResult(AutomationContract.Status.DONE, text = "No rain today.", chatId = chat, requestId = "r1"), f.workerEnds(ScheduledRun.Result.SKIPPED))
    }

    @Test
    fun `a retry after the process died mid-run replies with the interruption it recorded`() = runTest {
        val f = fixture()
        f.request()
        val chat = f.graph.conversations.create(ScriptedProvider.config.id).id
        f.graph.database.scheduledTaskDao.upsert(f.task().copy(runWorkId = "w1", runConversationId = chat, runStartedAt = 0))

        assertEquals(ScheduledRun.Result.SKIPPED, f.go())
        assertEquals(RunReport(TaskRunOutcome.STOPPED, ScheduledRun.INTERRUPTED_SUMMARY, noNews = false, conversationId = chat), f.reports.single())
        assertEquals(AutomationResult(AutomationContract.Status.FAILED, error = ScheduledRun.INTERRUPTED_SUMMARY, chatId = chat, requestId = "r1"), f.workerEnds(ScheduledRun.Result.SKIPPED))
    }

    @Test
    fun `a task another work holds is still reported as busy`() = runTest {
        val f = fixture()
        f.request()
        val chat = f.graph.conversations.create(ScriptedProvider.config.id).id
        f.graph.database.scheduledTaskDao.upsert(f.task().copy(runWorkId = "w-schedule", runConversationId = chat, runStartedAt = System.currentTimeMillis()))

        assertEquals(ScheduledRun.Result.SKIPPED, f.go())
        assertEquals(emptyList(), f.reports)
        assertEquals(AutomationResult(AutomationContract.Status.FAILED, error = AutomationBridge.SKIPPED_TASK, requestId = "r1"), f.workerEnds(ScheduledRun.Result.SKIPPED))
    }

    @Test
    fun `the worker's result follows what a retry found`() {
        val stop = RunReport(TaskRunOutcome.STOPPED, "Stopped", noNews = false, conversationId = "c")
        assertEquals(true to ScheduledRun.Result.SKIPPED.name, workerOutput(ScheduledRun.Result.SKIPPED, null).let { it.first to it.second.getString(TaskWorker.KEY_RESULT) })
        assertEquals(false to ScheduledRun.Result.FAILED.name, workerOutput(ScheduledRun.Result.SKIPPED, stop).let { it.first to it.second.getString(TaskWorker.KEY_RESULT) })
        assertEquals(true to ScheduledRun.Result.DONE.name, workerOutput(ScheduledRun.Result.SKIPPED, stop.copy(outcome = TaskRunOutcome.DONE)).let { it.first to it.second.getString(TaskWorker.KEY_RESULT) })
        assertEquals(false to ScheduledRun.Result.FAILED.name, workerOutput(ScheduledRun.Result.FAILED, stop.copy(outcome = TaskRunOutcome.FAILED)).let { it.first to it.second.getString(TaskWorker.KEY_RESULT) })
    }

    private companion object {
        const val TASK = "t-weather"
    }
}
