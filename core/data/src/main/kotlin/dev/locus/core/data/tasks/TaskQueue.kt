package dev.locus.core.data.tasks

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.locus.core.model.TaskConditions
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The part of WorkManager that [WorkManagerTaskWork] uses to set up and stop a task's schedule. A seam so a JVM
 * test can run the real scheduling decisions (and what they record in [TaskTimes]) without WorkManager.
 */
internal interface TaskQueue {
    /** The one run of [taskId] due at [due] at [minuteOfDay], replacing whatever waits under the task's name. */
    fun enqueueDaily(taskId: String, minuteOfDay: Int, due: Instant, now: Instant, conditions: TaskConditions)

    /** [taskId]'s periodic run, updating the one it has. */
    fun enqueuePeriodic(taskId: String, intervalMinutes: Long, conditions: TaskConditions, initialDelayMillis: Long)

    fun cancelUnique(name: String)

    fun cancelTagged(tag: String)
}

/** [TaskQueue] on WorkManager. */
internal class WorkManagerTaskQueue(private val work: () -> WorkManager) : TaskQueue {
    override fun enqueueDaily(taskId: String, minuteOfDay: Int, due: Instant, now: Instant, conditions: TaskConditions) {
        enqueueDailyRun(work(), taskId, minuteOfDay, due, now, conditions, ExistingWorkPolicy.REPLACE)
    }

    override fun enqueuePeriodic(taskId: String, intervalMinutes: Long, conditions: TaskConditions, initialDelayMillis: Long) {
        work().enqueueUniquePeriodicWork(
            taskWorkName(taskId),
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<TaskWorker>(intervalMinutes, TimeUnit.MINUTES)
                .setInputData(workDataOf(TaskWorker.KEY_TASK_ID to taskId))
                .setConstraints(TaskConstraints.of(conditions))
                .setInitialDelay(initialDelayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .build(),
        )
    }

    override fun cancelUnique(name: String) {
        work().cancelUniqueWork(name)
    }

    override fun cancelTagged(tag: String) {
        work().cancelAllWorkByTag(tag)
    }
}
