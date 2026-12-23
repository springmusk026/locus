package dev.locus.core.data.tasks

import androidx.work.WorkInfo
import androidx.work.workDataOf
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.database.TriggerEventEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TriggerDecision
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A run's own result, returned by its worker for whoever started it (#673). */
class RunReportTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    @Test
    fun `a report goes through the worker's output data, its summary cut to fit`() {
        val report = RunReport(TaskRunOutcome.DONE, "Dry all week.", noNews = true, conversationId = "c1")
        assertEquals(report, RunReport.from(workDataOf(TaskWorker.KEY_RESULT to "DONE", *report.toPairs())))

        val long = report.copy(summary = "é".repeat(RunReport.MAX_SUMMARY_CHARS * 3))
        val data = workDataOf(*long.toPairs())
        assertEquals(RunReport.MAX_SUMMARY_CHARS, RunReport.from(data)!!.summary.length)
        assertTrue(data.toByteArray().size <= androidx.work.Data.MAX_DATA_BYTES)
    }

    @Test
    fun `output without a report (a cancelled worker, or one from before reports) has none`() {
        assertNull(RunReport.from(workDataOf(TaskWorker.KEY_RESULT to "DONE")))
        assertNull(RunReport.from(workDataOf(RunReport.KEY_OUTCOME to "NOT_AN_OUTCOME", RunReport.KEY_CHAT to "c")))
    }

    @Test
    fun `a quiet run after an unread failure reports itself while the row keeps the failure`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val task = ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, 1_000, "old-chat", "Failed: timeout")
        g.database.scheduledTaskDao.upsert(task.copy(notifyMode = TaskNotify.NEWS.name, lastOutcome = TaskRunOutcome.FAILED.name))
        g.script(ScriptedProvider.text("Checked the forecast: dry all week.\nNO_NEWS"))
        val run = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets)
        val reports = mutableListOf<RunReport>()

        assertEquals(ScheduledRun.Result.DONE, run.run(TASK, "w1", runNow = true, stopReason = { 0 }, notify = { _, _, _ -> }, report = { reports += it }))

        val row = g.database.scheduledTaskDao.get(TASK)!!
        assertEquals(TaskRunOutcome.FAILED.name, row.lastOutcome)
        assertEquals("old-chat", row.lastConversationId)
        val report = reports.single()
        assertEquals(TaskRunOutcome.DONE, report.outcome)
        assertEquals("Checked the forecast: dry all week.", report.summary)
        assertTrue(report.noNews)
        assertNotEquals("old-chat", report.conversationId)
        assertTrue(report.conversationId.isNotEmpty())
    }

    @Test
    fun `a quiet run stopped after it recorded reports itself on retry, and the unread failure stays (#673)`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val task = ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, 1_000, "old-chat", "Failed: timeout")
        g.database.scheduledTaskDao.upsert(task.copy(notifyMode = TaskNotify.NEWS.name, lastOutcome = TaskRunOutcome.FAILED.name))
        g.script(ScriptedProvider.text("Checked the forecast: dry all week.\nNO_NEWS"))
        val records = RunRecords(java.io.File(g.root, "run-records"))
        val run = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, records = records)
        val reports = mutableListOf<RunReport>()
        val notified = mutableListOf<String>()
        fun go() = async {
            run.run(TASK, "w1", runNow = true, stopReason = { WorkInfo.STOP_REASON_QUOTA }, notify = { _, text, _ -> notified += text }, report = { reports += it })
        }
        // Android stops the worker once the run is recorded, before it is announced and the task released.
        val stopped = CompletableDeferred<Unit>()
        run.afterRecord = { stopped.complete(Unit); awaitCancellation() }
        val first = go()
        stopped.await()
        first.cancel()
        runCatching { first.await() }
        val recorded = reports.single()
        assertEquals("w1", g.database.scheduledTaskDao.get(TASK)!!.runWorkId)

        // WorkManager runs the same work again.
        run.afterRecord = {}
        reports.clear()
        assertEquals(ScheduledRun.Result.SKIPPED, go().await())
        assertEquals(recorded, reports.single())
        assertEquals(TaskRunOutcome.DONE, recorded.outcome)
        assertTrue(recorded.noNews)
        val row = g.database.scheduledTaskDao.get(TASK)!!
        assertEquals(TaskRunOutcome.FAILED.name, row.lastOutcome)
        assertEquals("old-chat", row.lastConversationId)
        assertEquals("Failed: timeout", row.lastSummary)
        assertNull(row.runWorkId)
        assertEquals(emptyList(), notified)
        // Kept past the release: WorkManager may run this occurrence once more before it writes the worker's result down.
        assertEquals(recorded, records.read("w1"))
    }

    @Test
    fun `a quiet run killed between its record and its row keeps the unread result and reports itself on retry (#716)`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val task = ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, 1_000, "old-chat", "Rain after 3 pm.")
        g.database.scheduledTaskDao.upsert(task.copy(notifyMode = TaskNotify.NEWS.name, lastOutcome = TaskRunOutcome.DONE.name))
        g.script(ScriptedProvider.text("Checked the forecast: dry all week.\nNO_NEWS"))
        val records = RunRecords(java.io.File(g.root, "run-records"))
        val reports = mutableListOf<RunReport>()
        val notified = mutableListOf<String>()
        suspend fun ScheduledRun.go() = run(TASK, "w1", runNow = true, stopReason = { 0 }, notify = { _, text, _ -> notified += text }, report = { reports += it })

        // Android kills Locus between the run's two writes: nothing after them runs.
        val dying = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, records = records)
        dying.betweenWrites = { throw ProcessDeath() }
        assertFailsWith<ProcessDeath> { dying.go() }
        assertEquals(emptyList(), reports)

        // WorkManager runs the same work again, in a new process.
        val retry = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, records = records)
        assertEquals(ScheduledRun.Result.SKIPPED, retry.go())
        val report = reports.single()
        assertEquals(TaskRunOutcome.DONE, report.outcome)
        assertEquals("Checked the forecast: dry all week.", report.summary)
        assertTrue(report.noNews)
        assertNotEquals("old-chat", report.conversationId)
        val row = g.database.scheduledTaskDao.get(TASK)!!
        assertEquals(TaskRunOutcome.DONE.name, row.lastOutcome)
        assertEquals("old-chat", row.lastConversationId)
        assertEquals("Rain after 3 pm.", row.lastSummary)
        assertEquals(1_000L, row.lastRunAt)
        assertNull(row.lastSeenRunAt)
        assertNull(row.runWorkId)
        assertEquals(emptyList(), notified)
        // Kept past the release: WorkManager may run this occurrence once more before it writes the worker's result down.
        assertEquals(report, records.read("w1"))
    }

    @Test
    fun `a run killed after its record and before its row and event gets them on retry (#716)`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, null, null, null, notifyMode = TaskNotify.ALWAYS.name))
        g.database.triggerEventDao.insert(TriggerEventEntity("e1", TASK, "NTFY", 0, "ntfy: disk", "disk is full", TriggerDecision.FIRED.name))
        g.script(ScriptedProvider.text("Freed 2 GB."))
        val records = RunRecords(java.io.File(g.root, "run-records"))
        val reports = mutableListOf<RunReport>()
        val notified = mutableListOf<String>()
        suspend fun ScheduledRun.go() =
            run(TASK, "w1", runNow = false, stopReason = { 0 }, notify = { _, text, _ -> notified += text }, eventId = "e1", report = { reports += it })

        val dying = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, records = records)
        dying.betweenWrites = { throw ProcessDeath() }
        assertFailsWith<ProcessDeath> { dying.go() }
        assertNull(g.database.scheduledTaskDao.get(TASK)!!.lastRunAt)

        val retry = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, records = records)
        assertEquals(ScheduledRun.Result.SKIPPED, retry.go())
        val report = reports.single()
        val row = g.database.scheduledTaskDao.get(TASK)!!
        assertEquals(TaskRunOutcome.DONE.name, row.lastOutcome)
        assertEquals("Freed 2 GB.", row.lastSummary)
        assertEquals(report.conversationId, row.lastConversationId)
        assertNull(row.runWorkId)
        val event = g.database.triggerEventRows.single { it.id == "e1" }
        assertEquals(TaskRunOutcome.DONE.name, event.outcome)
        assertEquals("Freed 2 GB.", event.detail)
        assertEquals(report.conversationId, event.conversationId)
        assertEquals(emptyList(), notified)
    }

    @Test
    fun `a retry of a run already on its row writes nothing again, so a seen result stays seen (#716)`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, null, null, null, notifyMode = TaskNotify.ALWAYS.name))
        g.script(ScriptedProvider.text("Rain after 3 pm."))
        val records = RunRecords(java.io.File(g.root, "run-records"))
        val notified = mutableListOf<String>()
        suspend fun ScheduledRun.go() = run(TASK, "w1", runNow = false, stopReason = { 0 }, notify = { _, text, _ -> notified += text })

        // Killed once the run is fully recorded, before it is announced and the task released.
        val dying = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, records = records)
        dying.afterRecord = { throw ProcessDeath() }
        assertFailsWith<ProcessDeath> { dying.go() }
        g.tasks.markSeen(TASK)
        val before = g.database.scheduledTaskDao.get(TASK)!!

        val retry = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, records = records)
        assertEquals(ScheduledRun.Result.SKIPPED, retry.go())
        val after = g.database.scheduledTaskDao.get(TASK)!!
        assertEquals(before.copy(runWorkId = null, runConversationId = null, runStartedAt = null), after)
        assertEquals(emptyList(), notified)
    }

    @Test
    fun `a quiet run killed between its record and its row, taken over by another work as stale, keeps the unread result (#716)`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val task = ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, 1_000, "old-chat", "Rain after 3 pm.")
        g.database.scheduledTaskDao.upsert(task.copy(notifyMode = TaskNotify.NEWS.name, lastOutcome = TaskRunOutcome.DONE.name))
        g.script(
            ScriptedProvider.text("Checked the forecast: dry all week.\nNO_NEWS"),
            ScriptedProvider.text("Checked again: still dry.\nNO_NEWS"),
        )
        val records = RunRecords(java.io.File(g.root, "run-records"))
        val notified = mutableListOf<String>()

        val dying = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, records = records)
        dying.betweenWrites = { throw ProcessDeath() }
        assertFailsWith<ProcessDeath> { dying.run(TASK, "w1", runNow = false, stopReason = { 0 }, notify = { _, _, _ -> }) }
        assertEquals("w1", g.database.scheduledTaskDao.get(TASK)!!.runWorkId)

        // w1 is never retried; a Run now long after finds its marker stale and takes the task over.
        val later = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, records = records)
        val now = System.currentTimeMillis() + ScheduledRun.MARKER_STALE.inWholeMilliseconds + 60_000
        later.clock = { now }
        assertEquals(ScheduledRun.Result.DONE, later.run(TASK, "w2", runNow = true, stopReason = { 0 }, notify = { _, text, _ -> notified += text }))

        val row = g.database.scheduledTaskDao.get(TASK)!!
        assertEquals(TaskRunOutcome.DONE.name, row.lastOutcome)
        assertEquals("old-chat", row.lastConversationId)
        assertEquals("Rain after 3 pm.", row.lastSummary)
        assertEquals(1_000L, row.lastRunAt)
        assertNull(row.lastSeenRunAt)
        assertNull(row.runWorkId)
        assertEquals(emptyList(), notified)
        // w1's own work may still be retried, days later: it must find its run done, not send it again.
        assertNotNull(records.read("w1"), "the taken-over run's record stays for its own work's retry")
    }

    /** The process going away: no catch in the run sees it, as none would. */
    private class ProcessDeath : Error()

    @Test
    fun `a run that leaves without sending anything reports nothing`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, false, 0, null, null, null))
        val run = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets)
        val reports = mutableListOf<RunReport>()

        // A paused task's scheduled run is skipped.
        assertEquals(ScheduledRun.Result.SKIPPED, run.run(TASK, "w1", runNow = false, stopReason = { 0 }, notify = { _, _, _ -> }, report = { reports += it }))
        assertEquals(emptyList(), reports)
    }

    private companion object {
        const val TASK = "t-weather"
    }
}
