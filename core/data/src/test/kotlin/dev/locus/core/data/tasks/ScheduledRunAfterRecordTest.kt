package dev.locus.core.data.tasks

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
import kotlin.test.assertNull

/** A failure after a run's outcome is recorded (the notification) doesn't change that outcome (#640). */
class ScheduledRunAfterRecordTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    @Test
    fun `a notification that throws leaves a finished run done, notified once and its claim released`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity("t", "Weather", "Will it rain?", 60, true, 0, null, null, null, notifyMode = TaskNotify.ALWAYS.name))
        g.script(ScriptedProvider.text("Rain after 3 pm."))
        val run = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secretResolver, g.httpClient, g.secrets)
        var notified = 0

        val result = run.run("t", "w1", runNow = false, stopReason = { 0 }, notify = { _, _, _ ->
            notified++
            error("notification service is gone")
        })

        assertEquals(ScheduledRun.Result.DONE, result)
        assertEquals(1, notified)
        val task = g.database.scheduledTaskDao.get("t")!!
        assertEquals(TaskRunOutcome.DONE.name, task.lastOutcome)
        assertEquals("Rain after 3 pm.", task.lastSummary)
        assertNull(task.runWorkId)
    }
}
