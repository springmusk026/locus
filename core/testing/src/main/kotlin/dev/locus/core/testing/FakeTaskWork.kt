package dev.locus.core.testing

import dev.locus.core.data.tasks.RunNowRequest
import dev.locus.core.data.tasks.RunNowState
import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.data.tasks.RunReport
import dev.locus.core.data.tasks.ScheduleState
import dev.locus.core.data.tasks.TaskSchedule
import dev.locus.core.data.tasks.TaskWork
import dev.locus.core.model.TaskConditions
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * WorkManager for tasks, in memory: what is scheduled, and each task's Run now, which stays
 * [RunNowStatus.QUEUED] until a test moves it on with [setRunNow].
 */
class FakeTaskWork : TaskWork {
    /** A task's schedule: its period and conditions. */
    data class Scheduled(val intervalMinutes: Long, val conditions: TaskConditions)

    val scheduled = mutableMapOf<String, Scheduled>()
    val runNowCalls = mutableListOf<String>()
    private val runNow = MutableStateFlow<Map<String, RunNowState>>(emptyMap())

    /**
     * Moves [taskId]'s Run now to [status] (null: as if WorkManager pruned it). A finished one carries the [report]
     * its worker returned; none, as a cancelled worker (or one from before reports) leaves.
     */
    fun setRunNow(taskId: String, status: RunNowStatus?, report: RunReport? = null) {
        runNow.value = if (status == null) runNow.value - taskId else runNow.value + (taskId to RunNowState(status, report.takeIf { !status.active }))
    }

    /** Tasks whose result notifications were taken down because their results were seen (TestGraph's TaskResultNotices). */
    val resultsSeen = mutableListOf<String>()

    /** The first-run delay each schedule asked for. */
    val initialDelays = mutableMapOf<String, Long>()

    /** The time of day (minutes after local midnight) each task was asked to run at, when it was. */
    val timesOfDay = mutableMapOf<String, Int>()

    override fun schedule(taskId: String, intervalMinutes: Long, conditions: TaskConditions, initialDelayMillis: Long, timeOfDay: Int?) {
        scheduled[taskId] = Scheduled(intervalMinutes, conditions)
        initialDelays[taskId] = initialDelayMillis
        // A schedule set again without a time keeps the one it had, as the real one does; a period that isn't
        // whole days drops it.
        when {
            intervalMinutes % DAY_MINUTES != 0L -> timesOfDay.remove(taskId)
            timeOfDay != null -> timesOfDay[taskId] = timeOfDay
        }
        scheduleCalls += taskId
        onSchedule(timeOfDay)
    }

    /** Called with the time of day each [schedule] call asked for (null: none, keep the one it has). */
    var onSchedule: (Int?) -> Unit = {}

    /** Every [schedule] call, by task id, in order: one per reschedule. */
    val scheduleCalls = mutableListOf<String>()

    override fun cancel(taskId: String, timeOfDay: Int?, runs: Boolean) {
        scheduled.remove(taskId)
        timeOfDay?.let { timesOfDay[taskId] = it }
        if (runs) {
            stoppedRuns += taskId
            if (runNow.value[taskId]?.status?.active == true) setRunNow(taskId, RunNowStatus.FAILED)
            setEventRun(taskId, null)
        }
    }

    override fun cancelAllWork(forgetTimesExcept: Set<String>?) {
        scheduled.clear()
        watched.clear()
        forgetTimesExcept?.let { timesOfDay.keys.retainAll(it) }
    }

    override fun runNow(taskId: String, fromApp: String?): RunNowRequest {
        runNowCalls += taskId
        // KEEP: a run already waiting or running stays as it is.
        if (runNow.value[taskId]?.status?.active != true) setRunNow(taskId, RunNowStatus.QUEUED)
        return RunNowRequest(taskId, java.util.UUID.randomUUID())
    }

    // The enqueue lands at once here, so the task's current Run now is the one asked for.
    override suspend fun awaitRunNow(request: RunNowRequest): RunNowState =
        if (enqueueFails) RunNowState(RunNowStatus.FAILED, enqueueFailed = true) else runNow.map { it[request.taskId] }.filterNotNull().first { !it.status.active }

    /** Every Run now's enqueue fails, as WorkManager's can (its database full, say). */
    var enqueueFails = false

    override fun runNowState(taskId: String): Flow<RunNowState?> = runNow.map { it[taskId] }.distinctUntilChanged()

    private val schedules = MutableStateFlow<Map<String, ScheduleState>>(emptyMap())

    /** Moves [taskId]'s schedule to [state], as WorkManager would report it (null: nothing scheduled). */
    fun setSchedule(taskId: String, state: ScheduleState?) {
        schedules.value = if (state == null) schedules.value - taskId else schedules.value + (taskId to state)
    }

    override fun scheduleState(taskId: String): Flow<ScheduleState?> = schedules.map { it[taskId] }.distinctUntilChanged()

    /** Tasks whose trigger source is checked periodically, with whether the check needs a network. */
    val watched = mutableMapOf<String, Boolean>()

    /** Extra checks asked for: task id and delay. */
    val soonChecks = mutableListOf<Pair<String, Long>>()

    /** A run an event started. */
    data class Fired(val taskId: String, val eventId: String, val conditions: TaskConditions, val test: Boolean)

    val fired = mutableListOf<Fired>()

    override fun watch(taskId: String, needsNetwork: Boolean) {
        watched[taskId] = needsNetwork
    }

    override fun checkSoon(taskId: String, delayMillis: Long, needsNetwork: Boolean) {
        soonChecks += taskId to delayMillis
    }

    override fun unwatch(taskId: String) {
        watched.remove(taskId)
    }

    override fun fireEvent(taskId: String, eventId: String, conditions: TaskConditions, test: Boolean) {
        fired += Fired(taskId, eventId, conditions, test)
    }

    private val eventRuns = MutableStateFlow<Map<String, RunNowStatus>>(emptyMap())

    /** Moves [taskId]'s event runs to [status] (null: none). */
    fun setEventRun(taskId: String, status: RunNowStatus?) {
        eventRuns.value = if (status == null) eventRuns.value - taskId else eventRuns.value + (taskId to status)
    }

    override fun eventRuns(taskId: String): Flow<RunNowStatus?> = eventRuns.map { it[taskId] }.distinctUntilChanged()

    /** Tasks whose Run now and event runs were cancelled with their schedule, in order. */
    val stoppedRuns = mutableListOf<String>()

    /** Each run at a time of day handed on to its next one, by task id, in order. */
    val handOffs = mutableListOf<String>()

    /** Each schedule the start-up repair put back, by task id, in order. */
    val restored = mutableListOf<String>()

    // A run hands on to the next one in the same schedule: the task stays scheduled as it was.
    override suspend fun handOff(task: TaskSchedule, workId: java.util.UUID, minuteOfDay: Int, due: Long) {
        handOffs += task.taskId
    }

    override suspend fun missing(tasks: List<TaskSchedule>): List<TaskSchedule> = tasks.filter { !waiting(it) }

    override suspend fun restore(task: TaskSchedule): Boolean {
        if (waiting(task)) return false
        restored += task.taskId
        val network = task.watchNetwork
        if (network != null) watched[task.taskId] = network else scheduled[task.taskId] = Scheduled(task.intervalMinutes, task.conditions)
        return true
    }

    /** Whether something waits for [task]'s schedule: its watch for a polled trigger, its schedule otherwise. */
    private fun waiting(task: TaskSchedule) = if (task.watchNetwork != null) task.taskId in watched else task.taskId in scheduled
}

private const val DAY_MINUTES = 1_440L
