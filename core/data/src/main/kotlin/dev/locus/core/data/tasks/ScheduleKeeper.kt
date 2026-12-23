package dev.locus.core.data.tasks

import androidx.work.WorkInfo
import dev.locus.core.model.TaskConditions
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** A task's schedule as its row has it now, for [ScheduleUpkeep]. */
data class TaskSchedule(
    val taskId: String,
    val intervalMinutes: Long,
    val conditions: TaskConditions,
    /** When it last ran, epoch milliseconds: a plain period set up again waits a period after it, never less. */
    val lastRunAt: Long?,
    /** For an event task whose source is checked: whether the check needs a network. Null for a task on a schedule. */
    val watchNetwork: Boolean? = null,
)

/**
 * Keeping a task's WorkManager work in step with what is recorded for it, beside [TaskWork]'s scheduling: the next run
 * of a task at a time of day when one ends, and the start-up repair of a schedule that has no work waiting. Both are
 * called by [TaskRepository] under the task's lock, with the row as it is then, so they never cross an edit, a pause, a
 * delete or a restore (docs/design/scheduled-runs.md, "Between the answer and WorkManager's record").
 */
interface ScheduleUpkeep {
    /**
     * Work [workId], [task]'s run due at [due] at [minuteOfDay], has ended (finished, failed, skipped, or a retry that
     * sent nothing): its next run, as the task's slot says. Its own work cancelled (paused, deleted, a restore): nothing.
     * The slot still its run's: the next one, [TaskTiming.next], recorded and enqueued in its place. The slot moved on
     * (an edit, or an earlier hand-off of the same run that died half-way): nothing while another work waits under the
     * task's name, else the slot's run is put back, as [restore] does. The slot wins over what the worker was given.
     */
    suspend fun handOff(task: TaskSchedule, workId: UUID, minuteOfDay: Int, due: Long)

    /** Of [tasks], those whose schedule has no work waiting or running; one query when none is missing. */
    suspend fun missing(tasks: List<TaskSchedule>): List<TaskSchedule>

    /**
     * Sets [task]'s schedule up again unless a work already waits for it: a polled trigger's watch, the slot's next run
     * (a planned one still ahead exactly, a past one at the next occurrence after it), or a plain period's work, due a
     * period after the last run. False when something was waiting and nothing changed.
     */
    suspend fun restore(task: TaskSchedule): Boolean
}

/** The unique name of [id]'s trigger watch. */
internal fun triggerWatchName(id: String) = "trigger-$id"

/**
 * The run to put back for a task at [minuteOfDay] every [everyDays] days whose slot plans [planned]: that one while it is
 * still ahead; once past, the next occurrence after it (so a weekly task keeps its weekday, and a missed run is never
 * made up for); with none planned, the next [minuteOfDay].
 */
internal fun putBackDue(minuteOfDay: Int, everyDays: Int, planned: Instant?, now: Instant, zone: ZoneId): Instant = when {
    planned == null -> TaskTiming.first(minuteOfDay, now, zone)
    planned.isAfter(now) -> planned
    else -> TaskTiming.next(minuteOfDay, everyDays, planned, now, zone)
}

/** [ScheduleUpkeep] for [WorkManagerTaskWork], over its [TaskTimes] and [TaskQueue]. */
internal class ScheduleKeeper(
    private val timesOf: Lazy<TaskTimes>,
    private val queue: TaskQueue,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
    /** Starts a trigger's periodic check (TaskWork.watch). */
    private val watch: (taskId: String, needsNetwork: Boolean) -> Unit,
) : ScheduleUpkeep {
    private val times by timesOf

    /** Runs between a run's time being recorded and its enqueue; tests end the process here. */
    internal var afterSlot: suspend () -> Unit = {}

    /** Runs right after a run is enqueued; tests end the process here. */
    internal var afterEnqueue: suspend () -> Unit = {}

    override suspend fun handOff(task: TaskSchedule, workId: UUID, minuteOfDay: Int, due: Long) {
        // Paused, deleted or stopped for a restore: the cancel reached this work. A work WorkManager no longer has isn't
        // a cancel: an edit's REPLACE took its row, and the slot then names the work that replaced it.
        if (queue.state(workId) == WorkInfo.State.CANCELLED) return
        val id = task.taskId
        val ours = task.intervalMinutes % TaskTiming.DAY_MINUTES == 0L && TaskTiming.stillScheduled(minuteOfDay, due, times.timeOfDay(id), times.planned(id))
        // Moved on with a work waiting under the name (the user's edit, Run now's isn't under it): that work is the schedule.
        if (ours || queue.unfinished(taskWorkName(id)).none { it != workId }) {
            // From the first write on, all of it: a stop now would leave the time recorded and nothing enqueued.
            withContext(NonCancellable) {
                if (ours) {
                    val now = Instant.ofEpochMilli(clock())
                    val next = TaskTiming.next(minuteOfDay, days(task), Instant.ofEpochMilli(due), now, zone())
                    enqueueDaily(task, minuteOfDay, next, now)
                } else {
                    putBack(task)
                }
            }
        }
    }

    override suspend fun missing(tasks: List<TaskSchedule>): List<TaskSchedule> {
        val names = tasks.map(::nameOf)
        // A unique name has at most one unfinished work (REPLACE and UPDATE), so as many as names means none is missing.
        if (queue.unfinishedCount(names) >= names.size) return emptyList()
        return tasks.filter { queue.unfinished(nameOf(it)).isEmpty() }
    }

    override suspend fun restore(task: TaskSchedule): Boolean {
        // Looked at again: the hand-off or an edit may have enqueued it since the look that found it missing.
        val waiting = queue.unfinished(nameOf(task)).isNotEmpty()
        if (!waiting) withContext(NonCancellable) { putBack(task) }
        return !waiting
    }

    /** Puts back what [task]'s slot says, with nothing waiting for it. */
    private suspend fun putBack(task: TaskSchedule) {
        val id = task.taskId
        val minute = times.timeOfDay(id)
        val now = Instant.ofEpochMilli(clock())
        when {
            task.watchNetwork != null -> watch(id, task.watchNetwork)
            minute != null && task.intervalMinutes % TaskTiming.DAY_MINUTES == 0L ->
                enqueueDaily(task, minute, putBackDue(minute, days(task), times.planned(id)?.let(Instant::ofEpochMilli), now, zone()), now)
            else -> {
                // Never early: a period after the last run, or now when that has passed (or it never ran).
                val delay = task.lastRunAt?.let { it + task.intervalMinutes * MINUTE_MS - now.toEpochMilli() } ?: 0
                queue.enqueuePeriodic(id, task.intervalMinutes, task.conditions, delay.coerceAtLeast(0))
            }
        }
    }

    /** Records [due] as [task]'s planned run, then enqueues it (REPLACE under the task's name). */
    private suspend fun enqueueDaily(task: TaskSchedule, minuteOfDay: Int, due: Instant, now: Instant) {
        if (times.timeOfDay(task.taskId) != minuteOfDay || times.planned(task.taskId) != due.toEpochMilli()) times.setDaily(task.taskId, minuteOfDay, due.toEpochMilli())
        afterSlot()
        queue.enqueueDaily(task.taskId, minuteOfDay, due, now, task.conditions)
        afterEnqueue()
    }

    private fun nameOf(task: TaskSchedule) = if (task.watchNetwork != null) triggerWatchName(task.taskId) else taskWorkName(task.taskId)

    private fun days(task: TaskSchedule) = (task.intervalMinutes / TaskTiming.DAY_MINUTES).toInt().coerceAtLeast(1)

    private companion object {
        const val MINUTE_MS = 60_000L
    }
}
