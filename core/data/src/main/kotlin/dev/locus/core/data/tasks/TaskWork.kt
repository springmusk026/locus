package dev.locus.core.data.tasks

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import dev.locus.core.data.tasks.triggers.TriggerWorker
import dev.locus.core.model.TaskConditions
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** Where a "Run now" stands, from its WorkManager work (see [runNowStatus]). */
enum class RunNowStatus {
    /** Waiting to start: Run now needs a network connection. */
    QUEUED,

    /** Running now. */
    RUNNING,

    /** Ran; its outcome is in its worker's [RunReport] (and on the task, unless a quiet run kept an older unread result there). */
    DONE,

    /** Didn't run: another run of the same task was still going. */
    SKIPPED,

    /** Failed (the agent hit an error), or was cancelled before it finished. */
    FAILED,
    ;

    /** Still waiting or running: nothing to report yet. */
    val active: Boolean get() = this == QUEUED || this == RUNNING
}

/**
 * The status of a unique run-now work from its [state] and the [result] its worker returned
 * ([TaskWorker.KEY_RESULT], a [ScheduledRun.Result] name); null when there is no such work.
 */
internal fun runNowStatus(state: WorkInfo.State?, result: String?): RunNowStatus? = when (state) {
    null -> null
    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> RunNowStatus.QUEUED
    WorkInfo.State.RUNNING -> RunNowStatus.RUNNING
    WorkInfo.State.SUCCEEDED -> if (result == ScheduledRun.Result.SKIPPED.name) RunNowStatus.SKIPPED else RunNowStatus.DONE
    WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> RunNowStatus.FAILED
}

/**
 * The WorkManager side of scheduled tasks, behind an interface so [TaskRepository] (and the screens
 * built on it) run in JVM tests without WorkManager. What keeps the work in step with each task's slot
 * when a run ends and at start-up is [ScheduleUpkeep].
 */
interface TaskWork : ScheduleUpkeep {
    /**
     * Schedules [taskId] every [intervalMinutes] under [conditions], replacing its current schedule. The
     * first run waits [initialDelayMillis] (a template's "every morning at 7").
     *
     * With a [timeOfDay] (minutes after local midnight) and a period of whole days, the task instead runs at
     * that wall-clock time every period, in the user's zone: it keeps its hour when the clocks change.
     * A task set up that way keeps its time when it is scheduled again without one (a changed condition).
     */
    fun schedule(taskId: String, intervalMinutes: Long, conditions: TaskConditions, initialDelayMillis: Long = 0, timeOfDay: Int? = null)

    /**
     * Stops [taskId]'s schedule. With a [timeOfDay], records it as the task's time of day without scheduling it
     * (one picked while the task is off), used when it is scheduled again ([schedule] without a time keeps it).
     * With [runs], also cancels its runs outside the schedule, waiting or running: its Run now and every run its
     * events started. For a task turned off or deleted (docs/design/scheduled-runs.md).
     */
    fun cancel(taskId: String, timeOfDay: Int? = null, runs: Boolean = false)

    /**
     * Stops every scheduled run and trigger check. Each task's time of day and planned run stay recorded, so the
     * schedules set up again afterwards ([TaskRepository.rescheduleAll]) keep them. With [forgetTimesExcept], what is
     * recorded for every task whose id isn't in it (a task that no longer exists) is dropped.
     */
    fun cancelAllWork(forgetTimesExcept: Set<String>? = null)

    /** Enqueues a run of [taskId] now (kept if one is already waiting); returns the request, to wait for with [awaitRunNow]. */
    fun runNow(taskId: String, fromApp: String?): RunNowRequest

    /**
     * Waits for [request] (from [runNow]) to finish: how it ended, with its worker's [RunReport] when it returned one.
     * Never the run before it, which WorkManager may still list until the new request is enqueued (see [runNowEnd]).
     */
    suspend fun awaitRunNow(request: RunNowRequest): RunNowState

    /** [taskId]'s latest run-now work as it changes, with its report once it ended; null when there is none. */
    fun runNowState(taskId: String): Flow<RunNowState?>

    /** Where [taskId]'s schedule stands as it changes: a run going, or when the next is due; null when nothing is scheduled. */
    fun scheduleState(taskId: String): Flow<ScheduleState?>

    /**
     * Checks [taskId]'s trigger source every 15 minutes (WorkManager's shortest period), replacing any
     * earlier watch; [needsNetwork] for ntfy and mail (docs/design/event-triggers.md).
     */
    fun watch(taskId: String, needsNetwork: Boolean)

    /** One extra check of [taskId]'s source after [delayMillis] (a calendar entry due before the next periodic check, or right after saving). */
    fun checkSoon(taskId: String, delayMillis: Long, needsNetwork: Boolean)

    /** Stops checking [taskId]'s source. */
    fun unwatch(taskId: String)

    /**
     * Enqueues the run event [eventId] started for [taskId], under the task's [conditions]. A [test] run
     * waits only for a network and isn't held while the phone is hot, like Run now.
     */
    fun fireEvent(taskId: String, eventId: String, conditions: TaskConditions, test: Boolean)

    /** Where [taskId]'s event runs stand: RUNNING while one runs, QUEUED while one waits, null when none does. */
    fun eventRuns(taskId: String): Flow<RunNowStatus?>
}

/** Takes down result notifications: [seen] when tasks' latest results were seen (docs/design/needs-you.md, "Finished"). */
fun interface TaskResultNotices {
    fun seen(taskIds: Collection<String>)

    /**
     * Chat [conversationId] was locked: every result notification with its words goes, whichever task it is from. The task's
     * row doesn't know them all: a newer run may be its latest by now, or the task may be deleted.
     */
    fun chatLocked(conversationId: String) = Unit
}

/** [TaskResultNotices] on Android's notifications. */
internal class AndroidTaskResultNotices(private val context: Context) : TaskResultNotices {
    override fun seen(taskIds: Collection<String>) {
        val manager = androidx.core.app.NotificationManagerCompat.from(context)
        taskIds.forEach { manager.cancel(TaskResultLink(it, "").notificationId) }
    }

    override fun chatLocked(conversationId: String) {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        runCatching { manager.activeNotifications }.getOrNull().orEmpty()
            .filter { it.notification.extras.getString(EXTRA_CHAT) == conversationId }
            .forEach { manager.cancel(it.id) }
    }

    companion object {
        /** On a result's notification: the chat its words come from. */
        const val EXTRA_CHAT = "dev.locus.result.chat"
    }
}

/**
 * Each task's time of day and planned next run, when it runs at a time of day: what the home-screen
 * widget's "Next" line is worked out from. Apart from [TaskWork], which only schedules.
 */
fun interface DailySlots {
    /** [taskId]'s slot, or null for a task on a plain period (or one never scheduled). */
    fun dailySlot(taskId: String): DailySlot?
}

/** [DailySlots] from what [WorkManagerTaskWork] and the worker record ([TaskTimes]). */
internal class TaskTimesSlots(private val timesOf: Lazy<TaskTimes>) : DailySlots {
    constructor(context: Context) : this(lazy { TaskTimes(context) })

    private val times by timesOf

    override fun dailySlot(taskId: String): DailySlot? = times.timeOfDay(taskId)?.let { DailySlot(it, times.planned(taskId)) }
}

/** A task that runs at [minuteOfDay] (minutes after local midnight); [planned] is the run enqueued last, epoch millis. */
data class DailySlot(val minuteOfDay: Int, val planned: Long?)

/** [TaskWork] on WorkManager. */
internal class WorkManagerTaskWork(
    private val context: Context,
    private val timesOf: Lazy<TaskTimes> = lazy { TaskTimes(context) },
    private val queue: TaskQueue = WorkManagerTaskQueue { WorkManager.getInstance(context) },
) : TaskWork {
    private val work get() = WorkManager.getInstance(context)

    private val times by timesOf
    internal var clock: () -> Long = System::currentTimeMillis
    internal var zone: () -> ZoneId = ZoneId::systemDefault

    /** The hand-off and the repair, on the same times, queue, clock and zone. */
    internal val keeper = ScheduleKeeper(timesOf, queue, { clock() }, { zone() }, ::watch)

    override suspend fun handOff(task: TaskSchedule, workId: java.util.UUID, minuteOfDay: Int, due: Long) = keeper.handOff(task, workId, minuteOfDay, due)

    override suspend fun missing(tasks: List<TaskSchedule>): List<TaskSchedule> = keeper.missing(tasks)

    override suspend fun restore(task: TaskSchedule): Boolean = keeper.restore(task)

    override fun schedule(taskId: String, intervalMinutes: Long, conditions: TaskConditions, initialDelayMillis: Long, timeOfDay: Int?) {
        val now = Instant.ofEpochMilli(clock())
        val daily = TaskTiming.dailyRun(intervalMinutes, timeOfDay, times.timeOfDay(taskId), times.planned(taskId)?.let(Instant::ofEpochMilli), now, zone())
        if (daily != null) {
            // One run at a time, enqueued for the next wall-clock time (a periodic request would keep its 24 hours
            // across a clock change). Each run enqueues the next when it ends (TaskWorker). REPLACE under the same
            // unique name: a periodic request (a task given a time of day in the editor) or the run waiting for the
            // old time is cancelled, so there is only ever one.
            val (at, due) = daily
            times.setDaily(taskId, at, due.toEpochMilli())
            queue.enqueueDaily(taskId, at, due, now, conditions)
            return
        }
        if (times.timeOfDay(taskId) != null) {
            // Back to a plain period: the one-time run under this name can't be updated into a periodic one.
            times.forgetDaily(taskId)
            queue.cancelUnique(workName(taskId))
        }
        queue.enqueuePeriodic(taskId, intervalMinutes, conditions, initialDelayMillis)
    }

    // A paused task keeps its time of day (in [times]) for when it is turned on again.
    override fun cancel(taskId: String, timeOfDay: Int?, runs: Boolean) {
        queue.cancelUnique(workName(taskId))
        timeOfDay?.let { times.keepTime(taskId, it) }
        if (runs) {
            queue.cancelUnique(runNowName(taskId))
            queue.cancelTagged(eventTag(taskId))
        }
    }

    // WorkManager tags each request with its worker's class name.
    // The times of day and planned runs stay: a restore doesn't carry them, and they are what the schedules set up
    // again afterwards pick up. The extra checks' due times go with the work they described.
    override fun cancelAllWork(forgetTimesExcept: Set<String>?) {
        queue.cancelTagged(TaskWorker::class.java.name)
        queue.cancelTagged(TriggerWorker::class.java.name)
        times.clearChecks()
        forgetTimesExcept?.let(times::retainOnly)
    }

    override fun watch(taskId: String, needsNetwork: Boolean) {
        work.enqueueUniquePeriodicWork(
            watchName(taskId),
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<TriggerWorker>(15, TimeUnit.MINUTES)
                .setInputData(workDataOf(TriggerWorker.KEY_TASK_ID to taskId))
                .setConstraints(checkConstraints(needsNetwork))
                .build(),
        )
    }

    @Synchronized
    override fun checkSoon(taskId: String, delayMillis: Long, needsNetwork: Boolean) {
        val now = clock()
        val due = now + delayMillis.coerceAtLeast(0)
        // A check already waiting for an earlier time stays: it works out when to look again. Replacing it
        // with a later one would hold back an event that is due sooner.
        if (!TaskTiming.replacesCheck(times.checkDue(taskId), due, now)) return
        times.setCheckDue(taskId, due)
        work.enqueueUniqueWork(
            "${watchName(taskId)}-soon",
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<TriggerWorker>()
                .setInputData(workDataOf(TriggerWorker.KEY_TASK_ID to taskId))
                .setInitialDelay(delayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setConstraints(checkConstraints(needsNetwork))
                .build(),
        )
    }

    override fun unwatch(taskId: String) {
        times.setCheckDue(taskId, null)
        queue.cancelUnique(watchName(taskId))
        queue.cancelUnique("${watchName(taskId)}-soon")
    }

    override fun fireEvent(taskId: String, eventId: String, conditions: TaskConditions, test: Boolean) {
        val request = OneTimeWorkRequestBuilder<TaskWorker>()
            .setInputData(workDataOf(TaskWorker.KEY_TASK_ID to taskId, TaskWorker.KEY_EVENT_ID to eventId))
            .setConstraints(if (test) TaskConstraints.runNow() else TaskConstraints.of(conditions))
            .addTag(TaskWorker.TAG_EVENT)
            .addTag(eventTag(taskId))
        if (test) request.addTag(TaskWorker.TAG_RUN_NOW)
        work.enqueueUniqueWork("${workName(taskId)}-event-$eventId", ExistingWorkPolicy.KEEP, request.build())
    }

    /** A check needs only what its source needs: a network for ntfy and mail, nothing for the calendar. */
    private fun checkConstraints(needsNetwork: Boolean) =
        Constraints.Builder().setRequiredNetworkType(if (needsNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED).build()

    override fun eventRuns(taskId: String): Flow<RunNowStatus?> =
        work.getWorkInfosByTagFlow(eventTag(taskId))
            .map { infos ->
                when {
                    infos.any { it.state == WorkInfo.State.RUNNING } -> RunNowStatus.RUNNING
                    infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED } -> RunNowStatus.QUEUED
                    else -> null
                }
            }
            .distinctUntilChanged()

    private fun watchName(id: String) = triggerWatchName(id)

    private fun eventTag(id: String) = "task-events-$id"

    /** Run-now enqueues not yet waited for, by request id: [awaitRunNow] waits for its own to land before it looks. */
    private val enqueues = java.util.concurrent.ConcurrentHashMap<java.util.UUID, androidx.work.Operation>()

    override fun runNow(taskId: String, fromApp: String?): RunNowRequest {
        val request = OneTimeWorkRequestBuilder<TaskWorker>()
            .setInputData(workDataOf(TaskWorker.KEY_TASK_ID to taskId, TaskWorker.KEY_FROM_APP to fromApp))
            .setConstraints(TaskConstraints.runNow())
            .addTag(TaskWorker.TAG_RUN_NOW)
            .build()
        enqueues[request.id] = work.enqueueUniqueWork(runNowName(taskId), ExistingWorkPolicy.KEEP, request)
        return RunNowRequest(taskId, request.id)
    }

    override suspend fun awaitRunNow(request: RunNowRequest): RunNowState {
        // Until the enqueue lands, the unique work can still be the run before, finished, with its own report. With no
        // enqueue to wait for (this instance didn't make it, or it was already waited for), the request has landed.
        val operation = enqueues.remove(request.id)
        // The enqueue failed: nothing will run for this request, and nothing the task row says is its own.
        if (operation != null && !landed(operation)) return RunNowState(RunNowStatus.FAILED, enqueueFailed = true)
        val info = work.getWorkInfosForUniqueWorkFlow(runNowName(request.taskId)).mapNotNull { runNowEnd(it, request.id, landed = true) }.first()
        return runNowState(info.state, info.outputData) ?: RunNowState(RunNowStatus.FAILED)
    }

    /** Waits for [operation]; false when it failed. */
    private suspend fun landed(operation: androidx.work.Operation): Boolean = try {
        operation.await()
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    override fun runNowState(taskId: String): Flow<RunNowState?> =
        work.getWorkInfosForUniqueWorkFlow(runNowName(taskId))
            .map { infos -> infos.lastOrNull()?.let { runNowState(it.state, it.outputData) } }
            .distinctUntilChanged()

    override fun scheduleState(taskId: String): Flow<ScheduleState?> =
        work.getWorkInfosForUniqueWorkFlow(workName(taskId)).map(::scheduleState).distinctUntilChanged()

    private fun workName(id: String) = taskWorkName(id)

    private fun runNowName(id: String) = "${workName(id)}-now"
}

/** The unique work name of [id]'s schedule: a periodic request, or the one run due next of a task at a time of day. */
internal fun taskWorkName(id: String) = "task-$id"

/**
 * Enqueues the run of [taskId] due at [due], carrying what its worker needs to enqueue the one after
 * (see [TaskTiming.next]): the time of day and when this one was due.
 */
internal fun enqueueDailyRun(
    work: WorkManager,
    taskId: String,
    minuteOfDay: Int,
    due: Instant,
    now: Instant,
    conditions: TaskConditions,
    policy: ExistingWorkPolicy,
) {
    work.enqueueUniqueWork(
        taskWorkName(taskId),
        policy,
        OneTimeWorkRequestBuilder<TaskWorker>()
            .setInputData(
                workDataOf(
                    TaskWorker.KEY_TASK_ID to taskId,
                    TaskWorker.KEY_AT_MINUTE to minuteOfDay,
                    TaskWorker.KEY_DUE to due.toEpochMilli(),
                ),
            )
            .setConstraints(TaskConstraints.of(conditions))
            .setInitialDelay((due.toEpochMilli() - now.toEpochMilli()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .build(),
    )
}
