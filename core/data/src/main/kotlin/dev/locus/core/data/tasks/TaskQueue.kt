package dev.locus.core.data.tasks

import androidx.concurrent.futures.await
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.workDataOf
import dev.locus.core.model.TaskConditions
import java.time.Instant
import java.util.UUID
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

    /**
     * The state of work [id]; null when WorkManager has no such work. Like the other two queries, it runs after every
     * enqueue and cancel made before it (WorkManager's one serial executor), so it sees them.
     */
    suspend fun state(id: UUID): WorkInfo.State?

    /** The ids of the works under unique name [name] that haven't finished: waiting, running or blocked. */
    suspend fun unfinished(name: String): List<UUID>

    /** How many works under all of [names] haven't finished, in one query. */
    suspend fun unfinishedCount(names: List<String>): Int
}

/** The states of a work that will still run, or runs now. */
internal val UNFINISHED: List<WorkInfo.State> = listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)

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

    // The ListenableFuture queries, not the Flow ones: only these are ordered after the enqueues and cancels before them.
    override suspend fun state(id: UUID): WorkInfo.State? = work().getWorkInfoById(id).await()?.state

    override suspend fun unfinished(name: String): List<UUID> =
        work().getWorkInfosForUniqueWork(name).await().filter { it.state in UNFINISHED }.map { it.id }

    override suspend fun unfinishedCount(names: List<String>): Int =
        if (names.isEmpty()) 0 else work().getWorkInfos(WorkQuery.Builder.fromUniqueWorkNames(names).addStates(UNFINISHED).build()).await().size
}
