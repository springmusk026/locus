package dev.locus.core.data.tasks

import androidx.work.WorkInfo
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskNotify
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
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A run that sent its prompt and never released the task (Android stopped it, or the process died), a Run now that
 * finds its marker stale, takes the task over and finishes, and then, maybe days later, WorkManager's retry of the first
 * work: it sends nothing, and the Run now's newer result stays the task's (docs/design/scheduled-runs.md).
 */
class StaleTakeoverRetryTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val records: RunRecords) {
        /** Prompts that reached the provider. */
        var prompts = 0
        val reports = mutableListOf<RunReport>()
        val notified = mutableListOf<String>()

        fun run(now: Long) = ScheduledRun(graph.tasks, graph.conversations, graph.settingsRepository, graph.runner, graph.secrets, records = records).also { it.clock = { now } }

        suspend fun ScheduledRun.go(workId: String, runNow: Boolean, attempt: Int = 0, reason: Int = 0) =
            run(TASK, workId, runNow, stopReason = { reason }, notify = { _, text, _ -> notified += text }, report = { reports += it }, attempt = attempt)

        suspend fun row() = graph.database.scheduledTaskDao.get(TASK)!!
    }

    private suspend fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, settings)
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, null, null, null, notifyMode = TaskNotify.ALWAYS.name))
        return Fixture(g, RunRecords(File(g.root, "run-records")))
    }

    @Test
    fun `stopped by Android, taken over by a Run now, then retried, sends no second prompt and keeps the newer row`() = runTest {
        val f = fixture()
        val asked = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        f.graph.http = { request ->
            if (request.url.host == "llm.test") {
                f.prompts++
                if (f.prompts == 1) {
                    asked.complete(Unit)
                    held.await()
                }
                respond(ScriptedProvider.text(if (f.prompts == 1) "Late answer." else "Dry all day."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        // The schedule's w1 is stopped by Android while its prompt is out: the marker stays for its retry.
        val first = with(f) { async { runCatching { run(T0).go("w1", runNow = false, reason = WorkInfo.STOP_REASON_QUOTA) } } }
        asked.await()
        first.cancel()
        first.join()
        held.complete(Unit)
        assertEquals("w1", f.row().runWorkId)
        val stopped = f.row()

        // A Run now long after finds w1's marker stale, takes the task over and finishes.
        assertEquals(ScheduledRun.Result.DONE, with(f) { run(T0 + STALE).go("w2", runNow = true) })
        val newer = f.row()
        assertEquals("Dry all day.", newer.lastSummary)
        f.reports.clear()

        // Then WorkManager retries w1.
        assertEquals(ScheduledRun.Result.SKIPPED, with(f) { run(T0 + STALE * 2).go("w1", runNow = false, attempt = 1) })

        assertEquals(2, f.prompts, "w1's prompt went out once, w2's once")
        assertEquals(RunReport(TaskRunOutcome.STOPPED, stopped.lastSummary!!, noNews = false, conversationId = stopped.lastConversationId!!), f.reports.single())
        assertEquals(newer, f.row(), "nothing written over the newer run")
    }

    @Test
    fun `killed after its prompt went out, taken over by a Run now, then retried, sends no second prompt and keeps the newer row`() = runTest {
        val f = fixture()
        f.graph.http = { request ->
            if (request.url.host == "llm.test") {
                f.prompts++
                respond(ScriptedProvider.text("Dry all day."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        // What w1 leaves when the process dies with its prompt out: its claim with the chat, and its record of the chat.
        val chat = f.graph.conversations.create(ScriptedProvider.config.id).id
        f.graph.database.scheduledTaskDao.upsert(f.row().copy(runWorkId = "w1", runConversationId = chat, runStartedAt = T0))
        f.records.sent("w1", chat)

        assertEquals(ScheduledRun.Result.DONE, with(f) { run(T0 + STALE).go("w2", runNow = true) })
        val newer = f.row()
        assertEquals("Dry all day.", newer.lastSummary)
        f.reports.clear()
        f.notified.clear()

        assertEquals(ScheduledRun.Result.SKIPPED, with(f) { run(T0 + STALE * 2).go("w1", runNow = false, attempt = 1) })

        assertEquals(1, f.prompts, "only w2 sent a prompt")
        assertEquals(RunReport(TaskRunOutcome.STOPPED, ScheduledRun.INTERRUPTED_SUMMARY, noNews = false, conversationId = chat), f.reports.single())
        assertEquals(newer, f.row(), "nothing written over the newer run")
        assertEquals(emptyList(), f.notified, "w2 already closed w1's run")
    }

    @Test
    fun `killed after its prompt went out and retried with its claim still held, is closed as interrupted and sends nothing`() = runTest {
        val f = fixture()
        f.graph.http = { request ->
            if (request.url.host == "llm.test") f.prompts++
            respond("", HttpStatusCode.NotFound)
        }
        val chat = f.graph.conversations.create(ScriptedProvider.config.id).id
        f.graph.database.scheduledTaskDao.upsert(f.row().copy(runWorkId = "w1", runConversationId = chat, runStartedAt = T0))
        f.records.sent("w1", chat)

        assertEquals(ScheduledRun.Result.SKIPPED, with(f) { run(T0 + 60_000).go("w1", runNow = false, attempt = 1) })

        assertEquals(0, f.prompts)
        val row = f.row()
        assertEquals(ScheduledRun.INTERRUPTED_SUMMARY, row.lastSummary)
        assertEquals(chat, row.lastConversationId)
        assertNull(row.runWorkId)
        assertEquals(RunReport(TaskRunOutcome.STOPPED, ScheduledRun.INTERRUPTED_SUMMARY, noNews = false, conversationId = chat), f.reports.single())
        assertTrue(f.notified.single().startsWith("Stopped: Locus was closed"))
    }

    @Test
    fun `a Run now can't take the task over while a retry is closing its earlier attempt`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(ScriptedProvider.config.id).id
        f.graph.database.scheduledTaskDao.upsert(f.row().copy(runWorkId = "w1", runConversationId = chat, runStartedAt = T0))
        f.records.sent("w1", chat)
        val inside = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        f.graph.tasks.whileLocked = { if (inside.complete(Unit)) go.await() }

        val retry = with(f) { async { run(T0 + STALE).go("w1", runNow = false, attempt = 1) } }
        inside.await()
        // The marker is stale by now, so only the lock keeps this claim out.
        val claim = async { f.graph.tasks.claim(TASK, "w2", T0 + STALE) }
        try {
            testScheduler.runCurrent()
            assertFalse(claim.isCompleted, "the claim waits for the retry")
            assertEquals("w1", f.row().runWorkId)
        } finally {
            go.complete(Unit)
        }
        assertEquals(ScheduledRun.Result.SKIPPED, retry.await())
        assertNull(claim.await()!!.abandoned, "the retry closed its own run first")
        assertEquals(ScheduledRun.INTERRUPTED_SUMMARY, f.row().lastSummary)
    }

    private companion object {
        const val TASK = "t-weather"
        val T0 = System.currentTimeMillis()

        /** Past [ScheduledRun.MARKER_STALE]. */
        val STALE = ScheduledRun.MARKER_STALE.inWholeMilliseconds + 60_000
    }
}
