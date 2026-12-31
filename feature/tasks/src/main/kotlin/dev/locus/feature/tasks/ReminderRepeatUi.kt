package dev.locus.feature.tasks

import dev.locus.core.designsystem.ChoiceChips
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.wordList
import dev.locus.core.model.asciiDigits
import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.DateSheet
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.formatDateTime
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.model.Recurrence
import dev.locus.core.model.Reminder
import dev.locus.core.model.ReminderRepeat
import dev.locus.core.model.RepeatUnit
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.TextStyle
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics

/** The repeat choices the reminder sheet offers, in order. */
internal enum class RepeatKind { ONCE, DAILY, WEEKDAYS, WEEKLY, MONTHLY, HOURLY }

/** How a series ends, in the sheet. */
internal enum class RepeatEnd { NEVER, AFTER, ON_DATE }

/**
 * What the reminder sheet's repeat editor holds (docs/design/phone-integrations.md, "Repeating reminders").
 * [every] and [count] are the text in their boxes, so a half-typed number isn't lost.
 */
internal data class RepeatDraft(
    val kind: RepeatKind = RepeatKind.ONCE,
    val every: String = "1",
    val days: Set<Int> = emptySet(),
    val end: RepeatEnd = RepeatEnd.NEVER,
    val count: String = DEFAULT_COUNT.toString(),
    val until: LocalDate? = null,
) {
    private val unit: RepeatUnit? get() = when (kind) {
        RepeatKind.ONCE -> null
        RepeatKind.DAILY -> RepeatUnit.DAYS
        RepeatKind.WEEKDAYS, RepeatKind.WEEKLY -> RepeatUnit.WEEKS
        RepeatKind.MONTHLY -> RepeatUnit.MONTHS
        RepeatKind.HOURLY -> RepeatUnit.HOURS
    }

    /** Whether "every" applies (not to once or weekdays). */
    val hasEvery: Boolean get() = kind != RepeatKind.ONCE && kind != RepeatKind.WEEKDAYS

    val everyNumber: Int? get() = if (hasEvery) every.trim().toIntOrNull() else 1

    /** The largest "every" for the chosen kind; 0 for once. */
    val maxEvery: Int get() = unit?.let(ReminderRepeat::maxEvery) ?: 0

    /** The rule this draft makes; null for once, or while a box holds something that isn't allowed. */
    fun rule(): ReminderRepeat? {
        val u = unit
        val n = everyNumber
        val times = count.trim().toIntOrNull()
        val endReady = when (end) {
            RepeatEnd.NEVER -> true
            RepeatEnd.AFTER -> times != null
            RepeatEnd.ON_DATE -> until != null
        }
        if (u == null || n == null || !endReady) return null
        val rule = ReminderRepeat(
            unit = u,
            every = n,
            days = when (kind) {
                RepeatKind.WEEKDAYS -> ReminderRepeat.WEEKDAYS
                RepeatKind.WEEKLY -> days.sorted()
                else -> emptyList()
            },
            count = times.takeIf { end == RepeatEnd.AFTER },
            until = until?.takeIf { end == RepeatEnd.ON_DATE }?.toString(),
        )
        return rule.takeIf { Recurrence.problem(it) == null }
    }

    /** Ready to save: once, or a rule that can be used. */
    val valid: Boolean get() = kind == RepeatKind.ONCE || rule() != null

    companion object {
        /** What "after N times" starts at. */
        const val DEFAULT_COUNT = 10

        /** The most digits a number box takes. */
        const val MAX_DIGITS = 4

        /** The draft for [r] as it repeats now. */
        fun of(r: Reminder): RepeatDraft {
            val rule = r.repeat ?: return RepeatDraft()
            val kind = when {
                rule.unit == RepeatUnit.HOURS -> RepeatKind.HOURLY
                rule.unit == RepeatUnit.DAYS -> RepeatKind.DAILY
                rule.unit == RepeatUnit.MONTHS -> RepeatKind.MONTHLY
                rule.isWeekdays -> RepeatKind.WEEKDAYS
                else -> RepeatKind.WEEKLY
            }
            return RepeatDraft(
                kind = kind,
                every = rule.every.toString(),
                days = if (kind == RepeatKind.WEEKLY) rule.weekdays().toSet() else emptySet(),
                // "After N" counts from the next time on when saved again, so it shows what is left.
                end = when {
                    rule.count != null -> RepeatEnd.AFTER
                    rule.until != null -> RepeatEnd.ON_DATE
                    else -> RepeatEnd.NEVER
                },
                count = (rule.left?.plus(1) ?: DEFAULT_COUNT).toString(),
                until = rule.untilDate(),
            )
        }

        val Saver: Saver<RepeatDraft, Any> = Saver(
            save = { d -> listOf(d.kind.name, d.every, d.days.joinToString(","), d.end.name, d.count, d.until?.toString().orEmpty()) },
            restore = { v ->
                @Suppress("UNCHECKED_CAST")
                val l = v as List<String>
                RepeatDraft(
                    RepeatKind.valueOf(l[0]), l[1], l[2].split(',').mapNotNull(String::toIntOrNull).toSet(), RepeatEnd.valueOf(l[3]), l[4],
                    l[5].takeIf { it.isNotEmpty() }?.let(LocalDate::parse),
                )
            },
        )
    }
}

/**
 * The next [n] times of [r] under [draft] (epoch ms), the way [dev.locus.core.data.device.Reminders.setRepeat]
 * would set them: from its next time, moved to a day the rule allows. Empty when the draft isn't ready.
 */
internal fun previewTimes(r: Reminder, draft: RepeatDraft, zone: ZoneId, n: Int = 3): List<Long> {
    val rule = draft.rule()
    val local = r.localAt?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
        ?: Instant.ofEpochMilli(r.at).atZone(zone).toLocalDateTime().withSecond(0).withNano(0)
    return when {
        draft.kind == RepeatKind.ONCE -> listOf(r.at)
        rule == null -> emptyList()
        else -> Recurrence.begin(rule, local, r.at, zone)?.let { Recurrence.times(it, n, zone) }.orEmpty()
    }
}

/**
 * How [rule] repeats, in the app's language: "Every weekday", "Every 2 weeks on Mon, Thu", "Every month on
 * day 31", with what is left ("3 more times", "until 31 Dec").
 */
internal fun repeatSummary(resources: Resources, rule: ReminderRepeat, zone: ZoneId): String {
    val locale = resources.configuration.locales[0]
    val n = rule.every
    // Every one ("Every day") has words of its own: some languages have no singular plural form to put it in.
    val how = when (rule.unit) {
        RepeatUnit.HOURS -> if (n == 1) resources.getString(R.string.tasks_reminder_summary_hour) else resources.getQuantityString(R.plurals.tasks_reminder_summary_hours, n, n)
        RepeatUnit.DAYS -> if (n == 1) resources.getString(R.string.tasks_reminder_summary_day) else resources.getQuantityString(R.plurals.tasks_reminder_summary_days, n, n)
        RepeatUnit.WEEKS -> if (rule.isWeekdays) resources.getString(R.string.tasks_reminder_summary_weekdays) else {
            val days = resources.wordList(runCatching { rule.weekdays() }.getOrDefault(rule.days).map { DayOfWeek.of(it).getDisplayName(TextStyle.SHORT, locale) })
            if (n == 1) resources.getString(R.string.tasks_reminder_summary_week, days) else resources.getQuantityString(R.plurals.tasks_reminder_summary_weeks, n, n, days)
        }
        RepeatUnit.MONTHS -> {
            val day = runCatching { rule.startLocal().dayOfMonth }.getOrDefault(1)
            if (n == 1) resources.getString(R.string.tasks_reminder_summary_month, day) else resources.getQuantityString(R.plurals.tasks_reminder_summary_months, n, n, day)
        }
    }
    val end = listOfNotNull(
        rule.left?.let { left -> if (left == 0) resources.getString(R.string.tasks_reminder_summary_last) else resources.getQuantityString(R.plurals.tasks_reminder_summary_left, left, left) },
        rule.untilDate()?.let { date ->
            val noon = date.atTime(java.time.LocalTime.NOON).atZone(zone).toInstant().toEpochMilli()
            resources.getString(R.string.tasks_reminder_summary_until, formatDateTime(noon, DateSkeleton.DAY_MONTH, locale, zone, null))
        },
    )
    return (listOf(how) + end).joinToString(" · ")
}

/**
 * A reminder still to come, opened from Scheduled tasks: when it is next due, how it repeats (once, daily,
 * weekdays, weekly on chosen days, monthly, every N days or hours) and when it ends (never, after N times, on a
 * date), with the next three times under the choice. Save changes the series from its next time on; Skip next
 * time drops only that one; Delete cancels it (a series: every time to come).
 */
@Composable
internal fun ReminderSheet(
    reminder: Reminder,
    now: Long,
    zone: ZoneId,
    onSave: (ReminderRepeat?) -> Unit,
    onSkip: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val initial = remember(reminder.id, reminder.repeat) { RepeatDraft.of(reminder) }
    var draft by rememberSaveable(reminder.id, stateSaver = RepeatDraft.Saver) { mutableStateOf(initial) }
    var pickingDate by rememberSaveable { mutableStateOf(false) }
    val resources = LocalResources.current
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val series = reminder.repeat != null
    LocusSheet(
        title = reminder.text,
        subtitle = stringResource(R.string.tasks_reminder_sheet_next, reminderSubtitle(resources, reminder.copy(snoozes = 0, repeat = null), now, zone, is24)),
        onDismiss = onDismiss,
        action = stringResource(R.string.tasks_reminder_sheet_save),
        actionEnabled = draft.valid && draft != initial,
        onAction = { onSave(draft.rule()) },
    ) {
        RepeatFields(draft, startDay = Instant.ofEpochMilli(reminder.at).atZone(zone).dayOfWeek.value) { draft = it }
        if (draft.kind != RepeatKind.ONCE) EndFields(draft, zone, onPickDate = { pickingDate = true }) { draft = it }
        RepeatPreview(reminder, draft, zone, is24)
        if (series) SupportingText(stringResource(R.string.tasks_reminder_series_note))
        ActionRow(contentPadding = androidx.compose.foundation.layout.PaddingValues()) {
            if (series) TextButton(onClick = onSkip) { Text(stringResource(R.string.tasks_reminder_skip)) }
            TextButton(onClick = onDelete) {
                Text(stringResource(if (series) R.string.tasks_reminder_delete_series else R.string.tasks_reminder_delete), color = Locus.colors.critical)
            }
        }
    }
    SheetWhen(pickingDate) {
        DateSheet(
            title = stringResource(R.string.tasks_reminder_until),
            date = draft.until ?: Instant.ofEpochMilli(reminder.at).atZone(zone).toLocalDate().plusMonths(1),
            earliest = Instant.ofEpochMilli(now).atZone(zone).toLocalDate(),
            onPick = { draft = draft.copy(until = it); pickingDate = false },
            onDismiss = { pickingDate = false },
        )
    }
}

/** Repeat: the kind, "every N units" and, for weekly, the days. [startDay] is picked first for weekly. */
@Composable
private fun RepeatFields(draft: RepeatDraft, startDay: Int, onChange: (RepeatDraft) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        Text(stringResource(R.string.tasks_reminder_repeat), style = LocusType.cardTitle)
        val kinds = listOf(
            R.string.tasks_reminder_kind_once, R.string.tasks_reminder_kind_daily, R.string.tasks_reminder_kind_weekdays,
            R.string.tasks_reminder_kind_weekly, R.string.tasks_reminder_kind_monthly, R.string.tasks_reminder_kind_hourly,
        ).map { stringResource(it) }
        ChoiceChips(kinds, draft.kind.ordinal) { i ->
            val kind = RepeatKind.entries[i]
            onChange(draft.copy(kind = kind, days = if (kind == RepeatKind.WEEKLY && draft.days.isEmpty()) setOf(startDay) else draft.days))
        }
        if (draft.hasEvery) EveryLine(draft, onChange)
        if (draft.kind == RepeatKind.WEEKLY) WeekdayChips(draft, onChange)
    }
}

/** "Every [N] days", with why the number can't be used. */
@Composable
private fun EveryLine(draft: RepeatDraft, onChange: (RepeatDraft) -> Unit) {
    val unitWords = when (draft.kind) {
        RepeatKind.HOURLY -> R.plurals.tasks_reminder_unit_hours
        RepeatKind.WEEKLY -> R.plurals.tasks_reminder_unit_weeks
        RepeatKind.MONTHLY -> R.plurals.tasks_reminder_unit_months
        else -> R.plurals.tasks_reminder_unit_days
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        val everyProblem = stringResource(R.string.tasks_reminder_every_invalid, draft.maxEvery).takeIf { draft.everyNumber?.let { it in 1..draft.maxEvery } != true }
        NumberLine(stringResource(R.string.tasks_reminder_every), draft.every, pluralStringResource(unitWords, draft.everyNumber ?: 2), everyProblem) { onChange(draft.copy(every = it)) }
        everyProblem?.let { Problem(it) }
    }
}

/** The days of the week a weekly reminder falls on, Monday first. */
@Composable
private fun WeekdayChips(draft: RepeatDraft, onChange: (RepeatDraft) -> Unit) {
    val locale = LocalResources.current.configuration.locales[0]
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        Text(stringResource(R.string.tasks_reminder_on_days), style = LocusType.cardTitle)
        ChipFlow {
            for (d in ReminderRepeat.WEEK_DAYS) {
                LocusChip(
                    DayOfWeek.of(d).getDisplayName(TextStyle.SHORT, locale),
                    variant = ChipVariant.Filter,
                    selected = d in draft.days,
                    onClick = { onChange(draft.copy(days = if (d in draft.days) draft.days - d else draft.days + d)) },
                    contentDescription = DayOfWeek.of(d).getDisplayName(TextStyle.FULL, locale),
                )
            }
        }
        if (draft.days.isEmpty()) Problem(stringResource(R.string.tasks_reminder_days_none))
    }
}

/** Ends: never, after N times, or on a date (a row that opens the date picker). */
@Composable
private fun EndFields(draft: RepeatDraft, zone: ZoneId, onPickDate: () -> Unit, onChange: (RepeatDraft) -> Unit) {
    val locale = LocalResources.current.configuration.locales[0]
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        Text(stringResource(R.string.tasks_reminder_ends), style = LocusType.cardTitle)
        ChoiceChips(
            listOf(stringResource(R.string.tasks_reminder_end_never), stringResource(R.string.tasks_reminder_end_after), stringResource(R.string.tasks_reminder_end_on)),
            draft.end.ordinal,
        ) { onChange(draft.copy(end = RepeatEnd.entries[it])) }
        when (draft.end) {
            RepeatEnd.NEVER -> Unit
            RepeatEnd.AFTER -> {
                val times = draft.count.trim().toIntOrNull()
                val countProblem = stringResource(R.string.tasks_reminder_count_invalid, ReminderRepeat.MAX_COUNT).takeIf { times?.let { it in 1..ReminderRepeat.MAX_COUNT } != true }
                NumberLine(stringResource(R.string.tasks_reminder_after), draft.count, pluralStringResource(R.plurals.tasks_reminder_unit_times, times ?: 2), countProblem) { onChange(draft.copy(count = it)) }
                countProblem?.let { Problem(it) }
            }
            RepeatEnd.ON_DATE -> JoinedList {
                piece {
                    ListRow(
                        stringResource(R.string.tasks_reminder_until),
                        subtitle = draft.until?.let { formatDateTime(it.atTime(java.time.LocalTime.NOON).atZone(zone).toInstant().toEpochMilli(), DateSkeleton.FULL_DATE, locale, zone, null) }
                            ?: stringResource(R.string.tasks_reminder_until_pick),
                        leading = { IconTile(LocusIcons.Calendar) },
                        trailing = { RowChevron() },
                        onClick = onPickDate,
                    )
                }
            }
        }
    }
}

/** What the choice does: the next three times, or why there are none. */
@Composable
private fun RepeatPreview(reminder: Reminder, draft: RepeatDraft, zone: ZoneId, is24: Boolean) {
    if (draft.kind == RepeatKind.ONCE) return
    val locale = LocalResources.current.configuration.locales[0]
    val times = remember(draft, reminder.at, reminder.localAt, zone) { previewTimes(reminder, draft, zone) }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        when {
            times.isNotEmpty() -> SupportingText(
                stringResource(R.string.tasks_reminder_next_times, times.joinToString(" · ") { formatDateTime(it, DateSkeleton.WEEKDAY_DAY_MONTH_TIME, locale, zone, is24) }),
            )
            draft.end == RepeatEnd.ON_DATE && draft.until != null -> Problem(stringResource(R.string.tasks_reminder_until_before))
        }
        if (draft.kind == RepeatKind.MONTHLY) SupportingText(stringResource(R.string.tasks_reminder_month_end_note))
    }
}

/** "Every [2] weeks", "After [10] times"; [problem] is why the number can't be saved, shown under it by the caller. */
@Composable
private fun NumberLine(before: String, value: String, after: String, problem: String?, onChange: (String) -> Unit) {
    // TalkBack names the box from the words around it ("Every … weeks, 2") and reads the problem with it.
    val label = stringResource(R.string.tasks_reminder_number_field, before, after)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text(before, style = LocusType.rowTitle)
        NumberBox(value, label, problem, onChange)
        Text(after, style = LocusType.rowTitle)
    }
}

/** Why the choice can't be saved yet, in place. */
@Composable
private fun Problem(text: String) {
    Text(text, style = LocusType.rowSupporting, color = Locus.colors.critical)
}

/** A small number box ("every [2] days"), digits only. */
@Composable
private fun NumberBox(value: String, label: String, problem: String?, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.asciiDigits(RepeatDraft.MAX_DIGITS)) },
        singleLine = true,
        isError = problem != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.width(Sizes.numberBox).semantics {
            contentDescription = label
            if (problem != null) error(problem)
        },
    )
}
