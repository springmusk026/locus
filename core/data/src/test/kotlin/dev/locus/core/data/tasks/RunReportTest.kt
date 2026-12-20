package dev.locus.core.data.tasks

import androidx.work.workDataOf
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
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
