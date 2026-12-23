package dev.locus.core.data.tasks

import android.app.Application
import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import dev.locus.core.data.tasks.TaskWorkerFixture.Companion.MINUTE
import dev.locus.core.data.tasks.TaskWorkerFixture.Companion.TASK
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [TaskRepository.repairSchedules] at start-up: an enabled task whose schedule has no work waiting gets it back as its
 * slot says, without ever running a missed occurrence; a task whose work is there, or a paused one, is left alone, and
 * when all is well WorkManager is asked once and nothing is written (docs/design/scheduled-runs.md).
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class ScheduleRepairTest {
    private val context = RuntimeEnvironment.getApplication()
    private val times get() = TaskTimes(context)

    private var now = NOW

    private fun TestScope.fixture() = TaskWorkerFixture(this, context).also { f ->
        f.clock = { now.toEpochMilli() }
        f.zone = ZoneOffset.UTC
    }

    private fun works() = WorkManager.getInstance(context).getWorkInfos(WorkQuery.fromStates(WorkInfo.State.entries)).get().map { it.id to it.state }.toSet()

    private fun prefs() = context.getSharedPreferences("task_times", Context.MODE_PRIVATE).all.toMap()

    /** Takes [name]'s work away, as a hand-off that died before its enqueue left it. */
    private fun lose(name: String = taskWorkName(TASK)) {
        WorkManager.getInstance(context).cancelUniqueWork(name).result.get()
    }

    @Test
    fun `with nothing missing it asks WorkManager once and changes nothing`() = runTest {
        val f = fixture()
        f.tasks.create("Daily", "Brief me", TaskTiming.DAY_MINUTES, firstRunMinuteOfDay = MINUTE)
        f.tasks.create("Hourly", "Check", 60)
        f.tasks.create("Topic", "Watch", 60, trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/locus-repair-853"))
        f.tasks.create("App", "React", 60, trigger = TaskTrigger(TriggerSource.APP))
        f.tasks.setEnabled(f.tasks.create("Paused", "Wait", 60), false)
        val works = works()
        val prefs = prefs()
        f.queue.queries = 0
        f.queue.enqueues = 0

        f.tasks.repairSchedules()

        assertEquals(1, f.queue.queries, "one query for every schedule")
        assertEquals(0, f.queue.enqueues)
        assertEquals(works, works())
        assertEquals(prefs, prefs())
    }

    @Test
    fun `a daily task with its planned run still ahead gets exactly that run back`() = runTest {
        val f = fixture()
        f.task(interval = TaskTiming.DAY_MINUTES)
        val planned = Instant.parse("2026-03-11T08:00:00Z")
        times.setDaily(TASK, MINUTE, planned.toEpochMilli())

        f.tasks.repairSchedules()

        assertEquals(planned.toEpochMilli() - now.toEpochMilli(), f.waiting().single().initialDelayMillis)
        assertEquals(planned.toEpochMilli(), times.planned(TASK))
    }

    @Test
    fun `a daily task whose planned run is past gets the next one, not the missed one`() = runTest {
        val f = fixture()
        f.task(interval = TaskTiming.DAY_MINUTES)
        times.setDaily(TASK, MINUTE, Instant.parse("2026-03-07T08:00:00Z").toEpochMilli())

        f.tasks.repairSchedules()

        // 08:00:30 now: today's 08:00 is past too, so tomorrow's.
        val next = Instant.parse("2026-03-11T08:00:00Z")
        assertEquals(next.toEpochMilli() - now.toEpochMilli(), f.waiting().single().initialDelayMillis)
        assertEquals(next.toEpochMilli(), times.planned(TASK))
    }

    @Test
    fun `a weekly task whose planned run is past keeps its weekday`() = runTest {
        val f = fixture()
        f.task(interval = 7 * TaskTiming.DAY_MINUTES)
        // A Thursday, three weeks back.
        val planned = Instant.parse("2026-02-19T08:00:00Z")
        times.setDaily(TASK, MINUTE, planned.toEpochMilli())

        f.tasks.repairSchedules()

        val next = Instant.parse("2026-03-12T08:00:00Z")
        assertEquals(planned.atZone(ZoneOffset.UTC).dayOfWeek, next.atZone(ZoneOffset.UTC).dayOfWeek)
        assertEquals(next.toEpochMilli(), times.planned(TASK))
        assertEquals(next.toEpochMilli() - now.toEpochMilli(), f.waiting().single().initialDelayMillis)
    }

    @Test
    fun `a plain period comes back a period after its last run, never early`() = runTest {
        val f = fixture()
        f.task(interval = 60, lastRunAt = now.minus(20, ChronoUnit.MINUTES).toEpochMilli())

        f.tasks.repairSchedules()

        val work = f.waiting().single()
        assertEquals(40 * 60_000L, work.initialDelayMillis)
        assertEquals(60 * 60_000L, work.periodicityInfo!!.repeatIntervalMillis)
    }

    @Test
    fun `a plain period whose next run is overdue comes back at once`() = runTest {
        val f = fixture()
        f.task(interval = 60, lastRunAt = now.minus(3, ChronoUnit.HOURS).toEpochMilli())

        f.tasks.repairSchedules()

        assertEquals(0L, f.waiting().single().initialDelayMillis)
    }

    @Test
    fun `a polled trigger gets its watch back, and one another app starts needs nothing`() = runTest {
        val f = fixture()
        f.task(interval = 60, triggerJson = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/locus-repair-853").toJson())

        f.tasks.repairSchedules()

        assertEquals(1, f.waiting(triggerWatchName(TASK)).size)
        assertEquals(emptyList(), f.waiting())

        f.task(interval = 60, triggerJson = TaskTrigger(TriggerSource.APP).toJson())
        lose(triggerWatchName(TASK))
        val works = works()
        f.queue.enqueues = 0
        f.tasks.repairSchedules()
        assertEquals(works, works())
        assertEquals(0, f.queue.enqueues)
    }

    @Test
    fun `a paused task is left alone`() = runTest {
        val f = fixture()
        f.task(interval = TaskTiming.DAY_MINUTES, enabled = false)
        times.setDaily(TASK, MINUTE, Instant.parse("2026-03-11T08:00:00Z").toEpochMilli())
        val prefs = prefs()

        f.tasks.repairSchedules()

        assertEquals(emptySet(), works())
        assertEquals(prefs, prefs())
    }

    @Test
    fun `run twice, it puts one work back`() = runTest {
        val f = fixture()
        f.tasks.create("Daily", "Brief me", TaskTiming.DAY_MINUTES, firstRunMinuteOfDay = MINUTE)
        val id = f.graph.database.scheduledTaskDao.observeAll().first().single().id
        lose(taskWorkName(id))

        f.tasks.repairSchedules()
        f.queue.enqueues = 0
        f.tasks.repairSchedules()

        assertEquals(1, f.waiting(taskWorkName(id)).size)
        assertEquals(0, f.queue.enqueues, "the second found it there")
    }

    @Test
    fun `a schedule put back while the repair waited for the task's lock isn't put back twice`() = runTest {
        val f = fixture()
        f.task(interval = TaskTiming.DAY_MINUTES)
        times.setDaily(TASK, MINUTE, Instant.parse("2026-03-11T08:00:00Z").toEpochMilli())
        // A run's hand-off (or an edit) got the lock first and enqueued the next run.
        f.tasks.whileLocked = { f.work.schedule(TASK, TaskTiming.DAY_MINUTES, TaskConditions()) }
        f.queue.enqueues = 0

        f.tasks.repairSchedules()

        assertEquals(1, f.waiting().size)
        assertEquals(1, f.queue.enqueues, "only the hand-off's")
        assertTrue(f.waiting().single().state == WorkInfo.State.ENQUEUED)
    }

    private companion object {
        /** Tuesday 10 March 2026, half a minute past 08:00, in UTC. */
        val NOW: Instant = Instant.parse("2026-03-10T08:00:30Z")
    }
}
