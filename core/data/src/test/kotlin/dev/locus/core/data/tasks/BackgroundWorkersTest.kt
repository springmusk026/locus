package dev.locus.core.data.tasks

import android.app.Application
import android.os.SystemClock
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import dev.locus.core.data.agent.WakeLockBudget
import dev.locus.core.data.linux.LinuxOps
import dev.locus.core.data.linux.LinuxSetup
import dev.locus.core.data.linux.LinuxSetupRequest
import dev.locus.core.data.linux.LinuxSetupWorker
import dev.locus.core.data.outbox.ReachMeOutboxWorker
import dev.locus.core.data.tasks.triggers.CalendarInstance
import dev.locus.core.data.tasks.triggers.CalendarReader
import dev.locus.core.data.tasks.triggers.TriggerSources
import dev.locus.core.data.tasks.triggers.TriggerWorker
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.linux.CommandResult
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.linux.SystemCarry
import dev.locus.core.linux.UpdatePlan
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.testWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.ConscryptMode
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The other workers' doWork: the trigger check, the reach-me outbox and the Linux setup job. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class BackgroundWorkersTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
    }

    /** A calendar that takes [readMs] to answer, then has no permission, or throws [error]. */
    private class SlowCalendar(private val readMs: Long, private val error: Throwable? = null) : CalendarReader {
        override fun hasPermission(): Boolean {
            SystemClock.sleep(readMs)
            error?.let { throw it }
            return false
        }

        override fun instances(from: Long, to: Long): List<CalendarInstance> = emptyList()
        override fun calendars(): List<String> = emptyList()
    }

    private suspend fun TestGraph.calendarTask() = database.scheduledTaskDao.upsert(
        ScheduledTaskEntity("t", "Standup", "Remind me", 15, true, 0, null, null, null, triggerJson = TaskTrigger(TriggerSource.CALENDAR).toJson()),
    )

    private fun triggerWorker(g: TestGraph, calendar: CalendarReader, budget: WakeLockBudget, input: Data) =
        testWorker(context, input) { c, p -> TriggerWorker(c, p, TriggerSources(g.tasks, g.httpClient, g.secretResolver, g.secrets, calendar), budget) }

    @Test
    fun `a trigger check records its problem on the task and its wake time, and succeeds`() = runTest {
        val g = TestGraph(backgroundScope)
        g.calendarTask()
        val budget = WakeLockBudget(MemoryLedger())
        val result = triggerWorker(g, SlowCalendar(30_000), budget, workDataOf(TriggerWorker.KEY_TASK_ID to "t")).doWork()
        assertEquals(Result.success(), result)
        assertTrue("NO_PERMISSION" in g.database.scheduledTaskDao.get("t")!!.triggerStateJson.orEmpty())
        assertEquals(30_000, budget.usedMs(System.currentTimeMillis()))
    }

    @Test
    fun `a trigger check that dies still records its wake time`() = runTest {
        val g = TestGraph(backgroundScope)
        g.calendarTask()
        val budget = WakeLockBudget(MemoryLedger())
        val worker = triggerWorker(g, SlowCalendar(20_000, AssertionError("fatal")), budget, workDataOf(TriggerWorker.KEY_TASK_ID to "t"))
        assertFailsWith<AssertionError> { worker.doWork() }
        assertEquals(20_000, budget.usedMs(System.currentTimeMillis()))
    }

    @Test
    fun `a trigger check without a task fails`() = runTest {
        val g = TestGraph(backgroundScope)
        assertEquals(Result.failure(), triggerWorker(g, SlowCalendar(0), WakeLockBudget(MemoryLedger()), Data.EMPTY).doWork())
    }

    @Test
    fun `the outbox worker succeeds on a flush, retries a failed one and rethrows a cancellation`() = runTest {
        val g = TestGraph(backgroundScope)
        val worker = { testWorker(context) { c, p -> ReachMeOutboxWorker(c, p, g.outbox) } }
        assertEquals(Result.success(), worker().doWork())
        g.outboxClock = { error("database closed") }
        assertEquals(Result.retry(), worker().doWork())
        g.outboxClock = { throw CancellationException("stopped") }
        assertFailsWith<CancellationException> { worker().doWork() }
    }

    /** Linux that installs at once, or fails with [installError]. */
    private class QuickLinux(private val installError: Exception? = null) : LinuxOps {
        override val status = MutableStateFlow<LinuxStatus>(LinuxStatus.NotInstalled)
        var installs = 0
        override suspend fun ensureInstalled() {
            installs++
            installError?.let { throw it }
            status.value = LinuxStatus.Ready
        }

        override suspend fun run(command: String, timeoutMs: Long, maxChars: Int) = CommandResult(0, "", timedOut = false, truncated = false)
        override suspend fun uninstall() = Unit
        override suspend fun repair() = "3.24.3"
        override val updateAvailable = false
        override suspend fun planUpdate(): UpdatePlan = error("no update")
        override suspend fun replaceSystem(plan: SystemCarry.Journal): SystemCarry.Journal = error("no update")
        override fun updateJournal(): SystemCarry.Journal? = null
        override fun saveUpdateJournal(journal: SystemCarry.Journal?) = Unit
        override fun keptUpdateJournal(): SystemCarry.Journal? = null
        override fun saveKeptUpdateJournal(journal: SystemCarry.Journal?) = Unit
    }

    /** The job WorkManager would run for an install started on [setup], as the launcher enqueues it. */
    private fun linuxJob(setup: LinuxSetup, started: List<LinuxSetupRequest>): LinuxSetupWorker {
        setup.install(emptyList())
        val r = started.single()
        val input = workDataOf(
            "packages" to r.packages.map { it.name }.toTypedArray(), "reinstall" to r.reinstall, "run" to r.run,
            "finishUpdate" to r.finishUpdate, "packagesAgain" to r.packagesAgain.toTypedArray(),
        )
        return testWorker(context, input) { c, p -> LinuxSetupWorker(c, p, setup) }
    }

    private class Recorder : LinuxSetup.Background {
        val started = mutableListOf<LinuxSetupRequest>()
        override fun start(request: LinuxSetupRequest, onRejected: (Throwable) -> Unit) {
            started += request
        }

        override fun cancel() = Unit
    }

    @Test
    fun `the Linux job runs the install it was given and ends the card`() = runTest {
        val linux = QuickLinux()
        val background = Recorder()
        val setup = LinuxSetup(linux, backgroundScope, background)
        assertEquals(Result.success(), linuxJob(setup, background.started).doWork())
        assertEquals(1, linux.installs)
        assertEquals(LinuxStatus.Ready, linux.status.value)
        assertEquals(false, setup.state.value.running)
        assertNull(setup.state.value.error)
    }

    @Test
    fun `a failed install ends the job without a retry, and the card says why`() = runTest {
        val linux = QuickLinux(java.io.IOException("network down"))
        val background = Recorder()
        val setup = LinuxSetup(linux, backgroundScope, background)
        assertEquals(Result.success(), linuxJob(setup, background.started).doWork())
        assertEquals(false, setup.state.value.running)
        assertTrue(setup.state.value.error != null)
    }
}
