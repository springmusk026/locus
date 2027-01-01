package dev.locus.core.data.tasks

import android.app.Application
import android.os.SystemClock
import androidx.work.ListenableWorker.Result
import dev.locus.core.data.tasks.TaskWorkerFixture.Companion.TASK
import dev.locus.core.llm.DeviceConditions
import dev.locus.core.llm.FixedDeviceConditions
import dev.locus.core.model.DeviceState
import dev.locus.core.model.ThermalLevel
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.postedTexts
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.ConscryptMode
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [TaskWorker.doWork]: what it returns, what it schedules next and the wake-lock time it records, when the run
 * succeeds, fails or is held for a hot phone (docs/design/scheduled-runs.md, docs/design/stay-awake.md).
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class TaskWorkerTest {
    private val context = RuntimeEnvironment.getApplication()

    /** Conditions that fail to read, a minute into the job. */
    private object BrokenConditions : DeviceConditions {
        override val state: StateFlow<DeviceState>
            get() {
                SystemClock.sleep(60_000)
                error("thermal service gone")
            }
    }

    @Test
    fun `a run that fails records its wake time, schedules the next day and fails`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task()
        f.conditions = BrokenConditions
        val due = System.currentTimeMillis() - 60_000
        val worker = f.worker(f.daily(due))

        assertFailsWith<IllegalStateException> { worker.doWork() }

        assertEquals(60_000, f.budget.usedMs(System.currentTimeMillis()))
        assertNotNull(f.nextDaily(), "the next day's run is enqueued after a failure too")
        assertTrue(TaskTimes(context).planned(TASK)!! > due)
    }

    @Test
    fun `a hot phone holds the run for a retry, which isn't a day's run`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task()
        f.conditions = FixedDeviceConditions(DeviceState(thermal = ThermalLevel.SEVERE))
        val due = System.currentTimeMillis() - 60_000

        assertEquals(Result.retry(), f.worker(f.daily(due)).doWork())
        assertNull(f.nextDaily())
        assertEquals(due, TaskTimes(context).planned(TASK))
        assertTrue(f.graph.database.conversationRows.isEmpty(), "nothing ran")
    }

    @Test
    fun `run now isn't held for heat`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task(interval = 60)
        f.conditions = FixedDeviceConditions(DeviceState(thermal = ThermalLevel.SEVERE))
        f.graph.script(ScriptedProvider.text("Plan: buy milk."))
        val input = androidx.work.workDataOf(TaskWorker.KEY_TASK_ID to TASK)
        val result = f.worker(input, tags = listOf(TaskWorker.TAG_RUN_NOW)).doWork()
        assertTrue(result is Result.Success, result.toString())
    }

    @Test
    fun `a run that succeeds notifies its answer and schedules the next day`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task()
        f.graph.script(ScriptedProvider.text("**Plan:** buy `milk`."))
        val due = System.currentTimeMillis() - 60_000

        val result = f.worker(f.daily(due)).doWork()

        assertTrue(result is Result.Success, result.toString())
        assertNotNull(f.nextDaily())
        assertTrue(TaskTimes(context).planned(TASK)!! > due)
        assertTrue(context.postedTexts().any { "Plan: buy milk." in it }, context.postedTexts().toString())
    }

    @Test
    fun `without a task id it fails at once`() = runTest {
        val f = TaskWorkerFixture(this, context)
        assertEquals(Result.failure(), f.worker(androidx.work.Data.EMPTY).doWork())
    }
}
