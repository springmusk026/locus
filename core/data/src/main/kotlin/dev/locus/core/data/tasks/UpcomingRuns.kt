package dev.locus.core.data.tasks

import java.time.Instant
import java.time.ZoneId

/**
 * The next [count] runs of a task scheduled every [intervalMinutes] from [firstRunAt] (minutes after local midnight,
 * or null for right after saving), as the scheduler will enqueue them: what the task sheet lists. A period of whole
 * days with a time of day keeps its wall-clock time in [zone] ([TaskTiming.first], then [TaskTiming.next] for each
 * one after), so a clock change between two runs doesn't move the later ones by an hour. Any other period is elapsed
 * time from the first run: the next [firstRunAt] on the clock ([TaskTiming.nextOnClock], the delay a new task's
 * first run waits), or [now].
 */
fun upcomingRuns(firstRunAt: Int?, intervalMinutes: Long, now: Instant, zone: ZoneId, count: Int): List<Instant> {
    if (firstRunAt != null && intervalMinutes > 0 && intervalMinutes % TaskTiming.DAY_MINUTES == 0L) {
        val days = (intervalMinutes / TaskTiming.DAY_MINUTES).toInt()
        // As TaskWorker does when a run ends: the next one from the one that was due.
        return generateSequence(TaskTiming.first(firstRunAt, now, zone)) { due -> TaskTiming.next(firstRunAt, days, due, due, zone) }
            .take(count)
            .toList()
    }
    val start = firstRunAt?.let { TaskTiming.nextOnClock(it, now, zone) } ?: now
    return List(count) { start.plusSeconds(intervalMinutes * it * SECONDS_PER_MINUTE) }
}

private const val SECONDS_PER_MINUTE = 60L
