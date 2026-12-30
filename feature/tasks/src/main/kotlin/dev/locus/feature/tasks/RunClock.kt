package dev.locus.feature.tasks

import android.content.res.Resources
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.formatDateTime
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** The clock a next run is worded by: [now], the user's [zone], and the phone's 12- or 24-hour setting (null: the language's own). */
internal data class RunClock(val now: Long, val zone: ZoneId, val is24Hour: Boolean? = null)

/**
 * When a task runs next, as a part of a sentence: "tomorrow at about 7:00" for one at a time of day ([onDays]), "in about 5
 * hours" for one on a plain period while that's within a day. Always "about": WorkManager starts a run at [at] at the
 * earliest, and Android may hold it. One already past waits for Android, or for the task's conditions.
 */
internal fun nextRunText(res: Resources, at: Long, onDays: Boolean, clock: RunClock): String {
    val minutes = (at - clock.now) / MINUTE_MS
    return when {
        at <= clock.now -> res.getString(R.string.tasks_next_due)
        !onDays && minutes < MINUTES_PER_HOUR -> (minutes.toInt() + 1).let { res.getQuantityString(R.plurals.tasks_next_minutes, it, it) }
        !onDays && minutes < MINUTES_PER_DAY -> ((minutes + MINUTES_PER_HOUR / 2) / MINUTES_PER_HOUR).toInt().let { res.getQuantityString(R.plurals.tasks_next_hours, it, it) }
        else -> dayText(res, at, clock)
    }
}

/** "today at about 7:00", "tomorrow …", "Friday …" within a week, then the date. */
private fun dayText(res: Resources, at: Long, clock: RunClock): String {
    val locale = res.configuration.locales[0]
    val time = formatDateTime(at, DateSkeleton.TIME, locale, clock.zone, clock.is24Hour)
    fun day(millis: Long) = Instant.ofEpochMilli(millis).atZone(clock.zone).toLocalDate()
    return when (ChronoUnit.DAYS.between(day(clock.now), day(at))) {
        0L -> res.getString(R.string.tasks_next_today, time)
        1L -> res.getString(R.string.tasks_next_tomorrow, time)
        in 2 until DAYS_PER_WEEK -> res.getString(R.string.tasks_next_day, formatDateTime(at, WEEKDAY, locale, clock.zone), time)
        else -> res.getString(R.string.tasks_next_day, formatDateTime(at, DateSkeleton.DAY_MONTH, locale, clock.zone), time)
    }
}

/** [nextRunText] standing alone, as a row's line: "Tomorrow at about 7:00". */
internal fun nextRunLine(res: Resources, at: Long, onDays: Boolean, clock: RunClock): String =
    nextRunText(res, at, onDays, clock).replaceFirstChar { it.titlecase(res.configuration.locales[0]) }

/** [schedule] and the next run after it, under a failed run: "Every 6 hours · Next in about 5 hours". */
internal fun scheduleAndNext(res: Resources, schedule: String, at: Long?, onDays: Boolean, clock: RunClock): String = when {
    at == null -> schedule
    at <= clock.now -> res.getString(R.string.tasks_next_after_due, schedule, nextRunText(res, at, onDays, clock))
    else -> res.getString(R.string.tasks_next_after, schedule, nextRunText(res, at, onDays, clock))
}

/** The weekday alone and in full, "Friday". */
private const val WEEKDAY = "EEEE"
private const val MINUTE_MS = 60_000L
private const val MINUTES_PER_HOUR = 60L
private const val MINUTES_PER_DAY = 1_440L
private const val DAYS_PER_WEEK = 7L
