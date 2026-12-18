package dev.locus.feature.tasks

import android.content.res.Resources
import dev.locus.core.data.tasks.triggers.TriggerMismatch
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.TaskCondition
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TriggerEventRecord
import dev.locus.core.model.TriggerSource
import dev.locus.core.model.TriggerSummary
import dev.locus.core.model.TriggerTitle

/*
 * A task's conditions, what its trigger waits for, its rate limit, why a test didn't match and its history
 * titles, in the app's language. Core keeps the English for the model and the logs; these word the same
 * data from this module's strings (docs/design/localization.md, "Text from the engine").
 */

/** "Only when charging, on Wi-Fi" ([TaskConditions.summary]). */
internal fun conditionsText(res: Resources, conditions: TaskConditions): String {
    val parts = conditions.parts.map { res.getString(it.res) }
    if (parts.isEmpty()) return res.getString(R.string.tasks_conditions_any)
    return res.getString(R.string.tasks_conditions_only, parts.reduce { all, next -> res.getString(R.string.tasks_conditions_join, all, next) })
}

private val TaskCondition.res: Int
    get() = when (this) {
        TaskCondition.CHARGING -> R.string.tasks_condition_charging
        TaskCondition.UNMETERED -> R.string.tasks_condition_wifi
        TaskCondition.BATTERY_NOT_LOW -> R.string.tasks_condition_battery
    }

/** "When an ntfy message arrives on ntfy.sh/alerts with “failed”" ([dev.locus.core.model.TaskTrigger.summary]). */
internal fun triggerSummaryText(res: Resources, summary: TriggerSummary): String =
    summary.filters.fold(startText(res, summary.start)) { text, filter -> filterText(res, text, filter) }

private fun startText(res: Resources, start: TriggerSummary.Start): String = when (start) {
    TriggerSummary.Start.CalendarStarts -> res.getString(R.string.tasks_trigger_summary_calendar_starts)
    is TriggerSummary.Start.CalendarBefore -> res.getQuantityString(R.plurals.tasks_trigger_summary_calendar_before, start.minutes, start.minutes)
    TriggerSummary.Start.NtfyArrives -> res.getString(R.string.tasks_trigger_summary_ntfy)
    TriggerSummary.Start.MailArrives -> res.getString(R.string.tasks_trigger_summary_mail)
    is TriggerSummary.Start.AppSends -> start.eventName?.let { res.getString(R.string.tasks_trigger_summary_app_event, it) }
        ?: res.getString(R.string.tasks_trigger_summary_app_any)
}

private fun filterText(res: Resources, text: String, filter: TriggerSummary.Filter): String = when (filter) {
    is TriggerSummary.Filter.With -> res.getString(R.string.tasks_trigger_summary_with, text, filter.words)
    is TriggerSummary.Filter.InCalendar -> res.getString(R.string.tasks_trigger_summary_in_calendar, text, filter.name)
    is TriggerSummary.Filter.OnTopic -> res.getString(R.string.tasks_trigger_summary_on_topic, text, filter.topic)
    is TriggerSummary.Filter.From -> res.getString(R.string.tasks_trigger_summary_from, text, filter.who)
    is TriggerSummary.Filter.About -> res.getString(R.string.tasks_trigger_summary_about, text, filter.words)
}

/** The rate limit after "At most one run every": "hour", "6 hours", "minute", "15 minutes". */
internal fun gapText(res: Resources, minutes: Int): String = when {
    minutes == MINUTES_PER_HOUR -> res.getString(R.string.tasks_trigger_gap_hour)
    minutes % MINUTES_PER_HOUR == 0 && minutes > MINUTES_PER_HOUR ->
        (minutes / MINUTES_PER_HOUR).let { res.getQuantityString(R.plurals.tasks_trigger_gap_hours, it, it) }
    minutes == 1 -> res.getString(R.string.tasks_trigger_gap_minute)
    else -> res.getQuantityString(R.plurals.tasks_trigger_gap_minutes, minutes, minutes)
}

/** Why a test event didn't match ([TriggerMismatch.english]), in the app's language. */
internal fun TriggerMismatch.uiText(): UiText = when (this) {
    is TriggerMismatch.MissingWord -> UiText.Res(R.string.tasks_mismatch_word, word)
    TriggerMismatch.OtherCalendar -> UiText.Res(R.string.tasks_mismatch_calendar)
    is TriggerMismatch.LowPriority -> UiText.Res(R.string.tasks_mismatch_priority, priority, min)
    TriggerMismatch.OtherSender -> UiText.Res(R.string.tasks_mismatch_sender)
    is TriggerMismatch.OtherEvent -> UiText.Res(R.string.tasks_mismatch_event, eventName)
    TriggerMismatch.AppNotAllowed -> UiText.Res(R.string.tasks_mismatch_app)
}

/**
 * A history row's title: one Locus wrote ("3 calendar entries", "Backup failed (+2 more)", or what an earlier
 * version stored, "3 calendar entrys") in the app's language; an event's own title as it is.
 */
internal fun historyTitle(res: Resources, event: TriggerEventRecord): String = when (val t = TriggerTitle.parse(event.source, event.title)) {
    is TriggerTitle.Grouped -> res.getQuantityString(t.source.groupRes, t.count, t.count)
    is TriggerTitle.WithMore -> res.getQuantityString(R.plurals.tasks_history_more, t.more, t.first, t.more)
    null -> event.title
}

private val TriggerSource.groupRes: Int
    get() = when (this) {
        TriggerSource.CALENDAR -> R.plurals.tasks_history_group_calendar
        TriggerSource.NTFY -> R.plurals.tasks_history_group_ntfy
        TriggerSource.MAIL -> R.plurals.tasks_history_group_mail
        TriggerSource.APP -> R.plurals.tasks_history_group_app
    }

private const val MINUTES_PER_HOUR = 60
