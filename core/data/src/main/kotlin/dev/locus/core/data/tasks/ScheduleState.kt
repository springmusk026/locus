package dev.locus.core.data.tasks

import androidx.work.WorkInfo

/**
 * Where a task's own schedule stands, apart from its Run now and its events' runs: [running] while a scheduled run goes,
 * else [nextAt], the earliest time (epoch millis) WorkManager may start the next one. Android may start it later (Doze,
 * the task's conditions), so a screen says "about"; one already past is due and waits for Android.
 */
data class ScheduleState(val running: Boolean = false, val nextAt: Long? = null)

/** [ScheduleState] from the works under a schedule's unique name; null when none waits or runs (a task turned off). */
internal fun scheduleState(infos: List<WorkInfo>): ScheduleState? = when {
    infos.any { it.state == WorkInfo.State.RUNNING } -> ScheduleState(running = true)
    // WorkInfo has Long.MAX_VALUE for one that isn't waiting.
    else -> infos.filter { it.state == WorkInfo.State.ENQUEUED && it.nextScheduleTimeMillis != Long.MAX_VALUE }
        .minOfOrNull { it.nextScheduleTimeMillis }?.let { ScheduleState(nextAt = it) }
}
