package dev.locus.core.data.tasks

import android.content.Context
import android.content.SharedPreferences

/**
 * What the WorkManager side of tasks needs to remember between runs without a database column: the time of
 * day a daily task runs at, when its next run is planned, and when each trigger's extra check is due. A
 * small preferences file. A backup doesn't carry it, and a restore leaves it as it is: a task of the restored
 * database that has an entry here keeps its time, and entries of tasks that are gone are dropped once the
 * schedules are set up again ([retainOnly]).
 */
internal class TaskTimes(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("task_times", Context.MODE_PRIVATE))

    /** Minutes after local midnight that [taskId] runs at each day, or null for a task on a plain period. */
    fun timeOfDay(taskId: String): Int? = prefs.getInt("at:$taskId", -1).takeIf { it >= 0 }

    /** Epoch milliseconds of [taskId]'s planned next run. */
    fun planned(taskId: String): Long? = prefs.getLong("due:$taskId", -1).takeIf { it >= 0 }

    /**
     * The next run of [taskId] is planned for [due], at [minuteOfDay]. This, [keepTime] and [forgetDaily] are written
     * through before they return (`commit`, not `apply`): the run is enqueued right after, and a process death must
     * never leave WorkManager with a run whose time isn't on disk, which the next run's hand-off and the start-up
     * repair go by ([ScheduleKeeper]). They block, so they are called off the main thread (TaskRepository's io).
     * Each returns false when the file couldn't be written.
     */
    fun setDaily(taskId: String, minuteOfDay: Int, due: Long): Boolean =
        prefs.edit().putInt("at:$taskId", minuteOfDay).putLong("due:$taskId", due).commit()

    /** [minuteOfDay] with no run planned yet (a paused task given a time): the next is worked out when it is scheduled. */
    fun keepTime(taskId: String, minuteOfDay: Int): Boolean =
        prefs.edit().putInt("at:$taskId", minuteOfDay).remove("due:$taskId").commit()

    fun forgetDaily(taskId: String): Boolean =
        prefs.edit().remove("at:$taskId").remove("due:$taskId").commit()

    /** When [taskId]'s waiting extra check is due, epoch milliseconds. */
    fun checkDue(taskId: String): Long? = prefs.getLong("check:$taskId", -1).takeIf { it >= 0 }

    fun setCheckDue(taskId: String, due: Long?) {
        prefs.edit().apply { if (due == null) remove("check:$taskId") else putLong("check:$taskId", due) }.apply()
    }

    /**
     * Forgets the extra checks that were waiting: their work was cancelled, so none is waiting any more, and a
     * stale due time would keep the next [dev.locus.core.data.tasks.TaskTiming.replacesCheck] from enqueuing one.
     */
    fun clearChecks() {
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith("check:") }.forEach { edit.remove(it) }
        edit.apply()
    }

    /** Drops everything recorded for a task whose id isn't in [taskIds] (a task the restored database doesn't have). */
    fun retainOnly(taskIds: Set<String>) {
        val edit = prefs.edit()
        prefs.all.keys.filter { key -> KEY_PREFIXES.any { key.startsWith(it) } && key.substringAfter(':') !in taskIds }.forEach { edit.remove(it) }
        edit.apply()
    }

    private companion object {
        val KEY_PREFIXES = listOf("at:", "due:", "check:")
    }
}
