package dev.locus.feature.tasks

import dev.locus.core.model.Reminder
import java.time.Instant

/**
 * The times the list says in words that change by themselves: [relative] ones as they get nearer or further ("in 5 minutes",
 * "2 hours ago"), [clocked] ones ("tomorrow at about 7:00") only at midnight and once they are past.
 */
internal data class SpokenTimes(val relative: List<Long>, val clocked: List<Long>) {
    companion object {
        /** What the rows of [tasks] and [reminders] say now, with those [open] showing their last run too. */
        fun of(tasks: List<TaskItem>, reminders: List<Reminder>, open: Collection<String>, now: Long): SpokenTimes {
            val next = tasks.filter { it.task.enabled }.mapNotNull { item -> item.nextAt?.takeIf { it > now }?.let { it to (item.timeOfDay != null) } }
            val past = tasks.filter { it.task.id in open || it.task.enabled && (!it.saysNextRun || hasFailed(it.task)) }.flatMap { listOfNotNull(it.task.lastRunAt, it.task.triggerCheckedAt) }
            return SpokenTimes(
                relative = next.filterNot { it.second }.map { it.first } + past + reminders.filter { it.upcoming && it.at > now }.map { it.at },
                clocked = next.filter { it.second }.map { it.first },
            )
        }
    }
}

/** When something said by [clock] first reads differently: at midnight at the latest. */
internal fun SpokenTimes.nextChange(clock: RunClock): Long {
    val midnight = Instant.ofEpochMilli(clock.now).atZone(clock.zone).toLocalDate().plusDays(1).atStartOfDay(clock.zone).toInstant().toEpochMilli()
    return (relative.mapNotNull { wordsChange(it, clock.now) } + clocked.filter { it > clock.now } + midnight).min()
}

/** When "in 5 minutes" or "2 hours ago" about [at] next changes: by the minute within an hour, else every half hour, as hours are rounded; a day or more past, only at midnight. */
private fun wordsChange(at: Long, now: Long): Long? {
    val away = at - now
    return when {
        away >= DAY_MS -> at - DAY_MS + 1
        away > 0 -> now + away % (if (away <= HOUR_MS) MINUTE_MS else HALF_HOUR_MS) + 1
        away > -DAY_MS -> (if (-away < HOUR_MS) MINUTE_MS else HALF_HOUR_MS).let { step -> now + step - (-away) % step }
        else -> null
    }
}

private const val MINUTE_MS = 60_000L
private const val HALF_HOUR_MS = 30 * MINUTE_MS
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS
