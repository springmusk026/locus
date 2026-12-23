package dev.locus.core.data.tasks

import android.app.Application
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import dev.locus.core.data.tasks.TaskWorkerFixture.Companion.TASK
import dev.locus.core.llm.FixedDeviceConditions
import dev.locus.core.model.DeviceState
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.ThermalLevel
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A periodic work keeps its id from one period to the next, so its run attempt tells a new occurrence (0) from a
 * retry of the same one (1 and up): each new period sends its prompt, and what an earlier period recorded never makes a
 * later one skip (docs/design/scheduled-runs.md, "Between the answer and WorkManager's record").
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class RunOccurrenceTest {
    private val context = RuntimeEnvironment.getApplication()
    private val input = workDataOf(TaskWorker.KEY_TASK_ID to TASK)

    @Test
    fun `the next period of the same work starts at attempt 0 and sends`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task(interval = 60)
        f.graph.script(ScriptedProvider.text("First."), ScriptedProvider.text("Second."))
        val id = UUID.randomUUID()

        assertTrue(f.worker(input, id = id).doWork() is ListenableWorker.Result.Success)
        val second = f.worker(input, id = id, attempt = 0, run = f.newRun()).doWork()

        assertTrue(second is ListenableWorker.Result.Success, second.toString())
        assertEquals("Second.", RunReport.from(second.outputData)?.summary)
        assertEquals(2, f.prompts())
    }

    @Test
    fun `the next period held for a hot phone sends on its retry, not taking the period before for its own`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task(interval = 60)
        f.graph.script(ScriptedProvider.text("First."), ScriptedProvider.text("Second."))
        val id = UUID.randomUUID()
        assertTrue(f.worker(input, id = id).doWork() is ListenableWorker.Result.Success)

        // The next period finds the phone hot and is held: WorkManager retries it, as attempt 1 of that period.
        f.conditions = FixedDeviceConditions(DeviceState(thermal = ThermalLevel.SEVERE))
        assertEquals(ListenableWorker.Result.retry(), f.worker(input, id = id, attempt = 0, run = f.newRun()).doWork())
        f.conditions = FixedDeviceConditions()
        val retry = f.worker(input, id = id, attempt = 1, run = f.newRun()).doWork()

        assertEquals("Second.", RunReport.from(retry.outputData)?.summary, "the retry ran this period's run")
        assertEquals(2, f.prompts())
        assertEquals("Second.", f.graph.database.scheduledTaskDao.get(TASK)!!.lastSummary)
    }

    @Test
    fun `end to end through WorkManager, both periods run under one id at attempt 0`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task(interval = 60)
        f.graph.script(ScriptedProvider.text("First."), ScriptedProvider.text("Second."))
        f.work.schedule(TASK, 60, TaskConditions())
        val id = f.waiting().single().id
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!

        // The first period runs once its conditions hold.
        driver.setAllConstraintsMet(id)
        assertTrue(f.finished.receive() is ListenableWorker.Result.Success)
        testScheduler.runCurrent()
        // WorkManager wrote the first period down: the same work waits for its next period, its attempts counted afresh.
        val between = WorkManager.getInstance(context).getWorkInfoById(id).get()!!
        assertEquals(WorkInfo.State.ENQUEUED, between.state)
        assertEquals(0, between.runAttemptCount)

        // The next one once its period has gone by, its conditions holding again (the test scheduler asks for both).
        driver.setAllConstraintsMet(id)
        driver.setPeriodDelayMet(id)
        assertTrue(f.finished.receive() is ListenableWorker.Result.Success)
        testScheduler.runCurrent()

        assertEquals(listOf(id to 0, id to 0), f.started)
        assertEquals(2, f.prompts())
        assertEquals("Second.", f.graph.database.scheduledTaskDao.get(TASK)!!.lastSummary)
    }
}
