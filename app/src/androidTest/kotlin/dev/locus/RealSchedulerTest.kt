package dev.locus

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.os.Build
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.testing.HiltAndroidTest
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.model.TaskRunOutcome
import dev.locus.testing.FakeModel
import dev.locus.testing.KeepDataAfter
import dev.locus.testing.KeepDataBefore
import dev.locus.testing.LocusTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.time.LocalTime
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * A daily task on Android's own job scheduler, without WorkManager's test driver, whose time comes after Locus was
 * ended and started again: it runs once, by itself, and the next day's run is set up.
 *
 * Two tests, two processes (see ProcessDeathTest): Android ends the app with the first test, and drops its jobs as it
 * does for a force-stopped app. Run the class whole. The task's time is the next whole minute that is at least
 * [LEAD_SECONDS] away, so the second test waits for up to a minute and a half.
 */
@HiltAndroidTest
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class RealSchedulerTest : LocusTest() {
    @Inject lateinit var tasks: TaskRepository

    override val realScheduler = true

    private val work get() = WorkManager.getInstance(context)

    private fun taskId() = runBlocking { tasks.tasks.first { list -> list.any { it.title == TITLE } }.single { it.title == TITLE }.id }

    private fun waiting(id: String) = work.getWorkInfosForUniqueWork("task-$id").get().filter { it.state == WorkInfo.State.ENQUEUED }

    private fun jobs(): List<JobInfo> = context.getSystemService(JobScheduler::class.java).run {
        // WorkManager keeps its jobs in a namespace of its own there.
        if (Build.VERSION.SDK_INT >= 34) pendingJobsInAllNamespaces.values.flatten() else allPendingJobs
    }

    @Test
    @KeepDataAfter
    fun a_aDailyTaskIsSetUp() {
        val at = LocalTime.now().plusSeconds(LEAD_SECONDS).plusMinutes(1)
        runBlocking { tasks.create(TITLE, "Say hello", TimeUnit.DAYS.toMinutes(1), firstRunMinuteOfDay = at.hour * 60 + at.minute) }
        val id = taskId()
        waitUntil("the run to wait") { waiting(id).size == 1 }
        waitUntil("Android to have a job for it") { jobs().isNotEmpty() }
        assertTrue("Nothing runs before its time", FakeModel.requests.isEmpty())
    }

    @Test
    @KeepDataBefore
    fun b_itRunsOnceAtItsTimeAfterARestart() {
        val id = taskId()
        try {
            waitUntil("the task to run at its time", timeoutMs = 180_000) { tasks.get(id)?.lastOutcome != null }
            assertEquals(TaskRunOutcome.DONE.name, runBlocking { tasks.get(id) }?.lastOutcome)
            waitUntil("the next day's run to wait") { waiting(id).size == 1 }
            val hours = TimeUnit.MILLISECONDS.toHours(waiting(id).single().nextScheduleTimeMillis - System.currentTimeMillis())
            assertTrue("The next run is $hours hours away", hours in 22..25)
            assertEquals("It asked the model once", 1, FakeModel.requests.size)
        } finally {
            work.cancelAllWork().result.get()
        }
    }

    private companion object {
        const val TITLE = "On Android's own scheduler"
        const val LEAD_SECONDS = 20L
    }
}
