package dev.locus.core.data.device

import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.bool
import dev.locus.core.agent.int
import dev.locus.core.agent.str
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.DeviceIntegrations
import dev.locus.core.model.Recurrence
import dev.locus.core.model.Reminder
import dev.locus.core.model.ReminderRepeat
import dev.locus.core.model.RepeatUnit
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How a reminder's alarm is set (docs/design/phone-integrations.md, "Timing"). [AndroidReminderAlarms] uses
 * AlarmManager: an exact alarm when the user granted "Alarms & reminders", otherwise a 10-minute window.
 */
interface ReminderAlarms {
    /** Whether exact alarms are allowed now (`canScheduleExactAlarms`). */
    fun exactAllowed(): Boolean

    /** Sets (or replaces) [reminder]'s alarm for [Reminder.at]; a time already past fires at once. */
    fun schedule(reminder: Reminder)

    fun cancel(id: String)
}

/** Shows a due reminder as a notification with Snooze and Done. */
interface ReminderNotifier {
    /** Whether Locus may post notifications now. */
    fun canNotify(): Boolean

    /**
     * [late]: it fires well after its time (the phone was off or asleep). [series]: for one time of a repeating
     * reminder, the series still going on (null once it has ended), so the notification can offer Stop repeating.
     */
    fun show(reminder: Reminder, late: Boolean, series: Reminder? = null)

    fun dismiss(id: String)
}

/**
 * Reminders set with `remind_me` (docs/design/phone-integrations.md): kept in the settings store, which
 * survives restarts, with an alarm each. Firing posts a notification and runs no model. Alarms are set
 * again after a reboot, an app update or a change to the exact-alarm permission ([rescheduleAll]),
 * because Android clears them on reboot.
 */
@Singleton
class Reminders @Inject constructor(
    internal val settings: SettingsRepository,
    internal val alarms: ReminderAlarms,
    private val notifier: ReminderNotifier,
) {
    /** The clock; tests and previews set it. */
    var clock: () -> Long = System::currentTimeMillis
    internal var ids: () -> String = { UUID.randomUUID().toString() }

    /** The phone's time zone now; tests set it. */
    internal var zone: () -> ZoneId = ZoneId::systemDefault

    /** Every reminder, soonest first: those still to come, then those shown and not yet answered. */
    val all: Flow<List<Reminder>> = settings.settings.map { s -> sorted(s.reminders) }.distinctUntilChanged()

    suspend fun current(): List<Reminder> = sorted(settings.current().reminders)

    fun exactTiming(): Boolean = alarms.exactAllowed()

    fun canNotify(): Boolean = notifier.canNotify()

    /**
     * A new reminder for [at]; throws [IllegalArgumentException] for a time in the past or too far ahead. With
     * [localAt] (a wall-clock time the user gave, [at] being that time in the current zone) it stays at that
     * wall-clock time when the zone changes. With [repeat] it is a series: the first time is [at] (moved to the
     * first day the rule allows), and every later one is worked out from it ([Recurrence]).
     */
    suspend fun add(text: String, at: Long, conversationId: String? = null, localAt: LocalDateTime? = null, repeat: ReminderRepeat? = null): Reminder {
        val now = clock()
        val clean = text.trim().take(MAX_TEXT)
        require(clean.isNotEmpty()) { "A reminder needs some text." }
        require(at > now - GRACE_MS) { "That time has passed." }
        require(at <= now + MAX_AHEAD_MS) { "Reminders can be at most a year ahead." }
        val base = Reminder(ids(), clean, at.coerceAtLeast(now), createdAt = now, conversationId = conversationId, localAt = localAt?.toString())
        val reminder = if (repeat == null) base else withRepeat(base, repeat, now, zone())
        settings.updateReminders { list ->
            require(list.count { it.upcoming } < Reminder.MAX) { "There are already ${Reminder.MAX} reminders; cancel some first." }
            prune(list + reminder, now)
        }
        alarms.schedule(reminder)
        return reminder
    }

    /** Removes [id] (from the list, its alarm and any notification); the reminder, or null when there was none. */
    suspend fun cancel(id: String): Reminder? {
        var gone: Reminder? = null
        settings.updateReminders { list -> gone = list.firstOrNull { it.id == id }; list.filterNot { it.id == id } }
        alarms.cancel(id)
        notifier.dismiss(id)
        return gone
    }

    /**
     * The alarm went off: shows the notification and records it as shown. Does nothing for a reminder that's gone
     * or not due. A repeating one stays upcoming: a shown copy of this time carries the notification (its own
     * Snooze and Done), and the series moves on to its next time after now, skipping any missed while the phone
     * was off, or ends.
     */
    suspend fun fire(id: String) {
        val now = clock()
        val zone = zone()
        var due: Reminder? = null
        var shown: Reminder? = null
        var series: Reminder? = null
        settings.updateReminders { list ->
            list.flatMap { r ->
                if (r.id != id || !r.upcoming || r.at > now + EARLY_MS) return@flatMap listOf(r)
                due = r
                if (r.repeat == null) return@flatMap listOf(r.copy(shownAt = now).also { shown = it })
                val one = r.copy(id = ids(), shownAt = now, repeat = null, seriesId = r.id, localAt = null, snoozes = 0)
                shown = one
                series = advance(r, after = now, zone)
                listOfNotNull(one, series)
            }
        }
        val reminder = due ?: return
        val notice = shown ?: return
        series?.let(alarms::schedule)
        // A snoozed time of a series still offers Stop repeating while the series goes on.
        val goingOn = series ?: reminder.seriesId?.let { sid -> settings.current().reminders.firstOrNull { it.id == sid && it.repeat != null } }
        notifier.show(notice, late = now - reminder.at > LATE_MS, series = goingOn)
    }

    /**
     * Skips a repeating reminder's next time (only that one): it moves on to the time after. Ends the series
     * when that was its last. Returns the series afterwards, or null when it ended or isn't a series.
     */
    suspend fun skipNext(id: String): Reminder? {
        val zone = zone()
        var moved: Reminder? = null
        var ended = false
        settings.updateReminders { list ->
            list.mapNotNull { r ->
                if (r.id != id || r.repeat == null || !r.upcoming) return@mapNotNull r
                advance(r, after = r.at, zone).also { moved = it; ended = it == null }
            }
        }
        if (ended) alarms.cancel(id)
        moved?.let(alarms::schedule)
        return moved
    }

    /**
     * Sets how a reminder still to come repeats: [rule] null makes a series a one-off at its next time; a rule
     * makes a one-off a series, or replaces a series' rule, from its next time on. Throws
     * [IllegalArgumentException] for a rule that can't be used; returns the reminder afterwards (null when gone).
     */
    suspend fun setRepeat(id: String, rule: ReminderRepeat?): Reminder? {
        val now = clock()
        var changed: Reminder? = null
        var problem: IllegalArgumentException? = null
        settings.updateReminders { list ->
            list.map { r ->
                if (r.id != id || !r.upcoming) return@map r
                try {
                    val plain = r.copy(repeat = null)
                    (if (rule == null) plain else withRepeat(plain, rule, now, zone())).also { changed = it }
                } catch (e: IllegalArgumentException) {
                    problem = e
                    r
                }
            }
        }
        problem?.let { throw it }
        changed?.let(alarms::schedule)
        return changed
    }

    /** Snooze from the notification: due again [Reminder.SNOOZE_MS] from now. */
    suspend fun snooze(id: String) {
        val now = clock()
        var next: Reminder? = null
        settings.updateReminders { list ->
            list.map { r -> if (r.id == id && r.repeat == null) r.copy(at = now + Reminder.SNOOZE_MS, shownAt = null, snoozes = r.snoozes + 1, localAt = null).also { next = it } else r }
        }
        notifier.dismiss(id)
        next?.let(alarms::schedule)
    }

    /** Done (or the notification swiped away): the reminder leaves the list. */
    suspend fun done(id: String) {
        settings.updateReminders { list -> list.filterNot { it.id == id } }
        alarms.cancel(id)
        notifier.dismiss(id)
    }

    /**
     * Sets every alarm again: after a reboot (Android clears alarms), an app update, the exact-alarm
     * permission being granted, a change of time or time zone, or app start. Reminders whose time passed while
     * the phone was off fire at once, as late ones. Old shown reminders are dropped. A reminder set for a
     * wall-clock time moves to that time in the zone the phone is in now.
     */
    suspend fun rescheduleAll() {
        val now = clock()
        val zone = zone()
        val kept = settings.updateReminders { list -> prune(list, now).map { it.inZone(zone) } }
        kept.filter { it.upcoming }.forEach(alarms::schedule)
    }

    companion object {
        const val MAX_TEXT = 300
        const val MAX_AHEAD_MS: Long = 366L * 24 * 60 * 60 * 1000

        /** A time up to this far in the past (a model rounding "now") still counts: it fires at once. */
        const val GRACE_MS: Long = 2 * 60 * 1000L

        /** An inexact alarm may come a little early on some phones; still fire it. */
        private const val EARLY_MS: Long = 60 * 1000L

        /** Fired this long after its time, the notification says it's late. */
        const val LATE_MS: Long = 15 * 60 * 1000L

        /** Most times a series is moved on at once: an hourly one off for a year is 8,784. */
        private const val MAX_STEPS = 10_000

        /**
         * [reminder] (one still to come) repeating by [rule] from its next time on: that time becomes the series'
         * first, and "after N times" counts from it. Throws [IllegalArgumentException] for a rule that can't be used
         * or a series that would have no time at all.
         */
        internal fun withRepeat(reminder: Reminder, rule: ReminderRepeat, now: Long, zone: ZoneId): Reminder {
            Recurrence.problem(rule)?.let { throw IllegalArgumentException(it) }
            val local = reminder.localAt?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
                ?: Instant.ofEpochMilli(reminder.at).atZone(zone).toLocalDateTime().withSecond(0).withNano(0)
            val series = Recurrence.begin(rule, local, reminder.at, zone) ?: throw IllegalArgumentException("The end date is before the first reminder.")
            require(series.startAt <= now + MAX_AHEAD_MS) { "Reminders can be at most a year ahead." }
            val wallClock = series.start.takeIf { rule.unit != RepeatUnit.HOURS }
            return reminder.copy(at = series.startAt.coerceAtLeast(now), localAt = wallClock, repeat = series)
        }

        /**
         * The series [r] moved past its current time to the first one after [after]; null when it has ended. Times
         * that passed while the phone was off are skipped (and count towards "after N times"), so a daily reminder
         * after three days off shows once, not three times.
         */
        internal fun advance(r: Reminder, after: Long, zone: ZoneId): Reminder? {
            var rule: ReminderRepeat? = r.repeat
            var local = r.localAt?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
            var at = r.at
            var steps = 0
            // At least one step: the series moves past its current time even when that is a moment after [after].
            do {
                val current = rule ?: break
                val next = Recurrence.next(current, local, at, zone)
                rule = next?.let { current.copy(done = current.done + 1) }
                local = next?.local
                at = next?.at ?: at
                steps++
            } while (at <= after && steps < MAX_STEPS)
            return rule?.takeIf { at > after }?.let { r.copy(at = at, localAt = local?.toString(), repeat = it, snoozes = 0) }
        }

        /** An upcoming reminder set for a wall-clock time, at that time in [zone]; any other as it is. */
        internal fun Reminder.inZone(zone: ZoneId): Reminder {
            val local = localAt?.takeIf { upcoming }?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() } ?: return this
            val moved = local.atZone(zone).toInstant().toEpochMilli()
            return if (moved == at) this else copy(at = moved)
        }

        internal fun prune(list: List<Reminder>, now: Long): List<Reminder> {
            val fresh = list.filter { it.upcoming || (it.shownAt ?: 0) > now - Reminder.KEEP_SHOWN_MS }
            if (fresh.size <= Reminder.MAX) return fresh
            // Over the cap: the oldest shown ones go first, never one still to come.
            val shown = fresh.filterNot { it.upcoming }.sortedBy { it.shownAt }
            val drop = shown.take(fresh.size - Reminder.MAX).map { it.id }.toSet()
            return fresh.filterNot { it.id in drop }
        }

        internal fun sorted(list: List<Reminder>) = list.sortedWith(compareBy<Reminder> { !it.upcoming }.thenBy { it.at })
    }
}

/** Stop repeating, from a shown time's notification: the series ends and this time is done. */
suspend fun Reminders.stopSeries(occurrenceId: String) {
    current().firstOrNull { it.id == occurrenceId }?.seriesId?.let { cancel(it) }
    done(occurrenceId)
}

/** remind_me, reminders_list and reminder_cancel (docs/design/phone-integrations.md). */
fun reminderTools(reminders: Reminders, zone: () -> ZoneId = ZoneId::systemDefault, now: () -> Long = System::currentTimeMillis): List<Tool> =
    listOf(RemindMe(reminders, zone, now), RemindersList(reminders, zone), ReminderCancel(reminders, zone))

private val WHEN = DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm", Locale.ROOT)

internal fun reminderTime(at: Long, zone: ZoneId): String = Instant.ofEpochMilli(at).atZone(zone).format(WHEN)

/**
 * How [repeat] repeats, in English for the model ("every weekday", "every 2 weeks on Mon, Fri", "every month on
 * day 31 (a shorter month's last day)"), with how it ends.
 */
internal fun repeatText(repeat: ReminderRepeat): String {
    fun every(one: String, many: String) = if (repeat.every == 1) "every $one" else "every ${repeat.every} $many"
    val day = runCatching { repeat.startLocal().dayOfMonth }.getOrNull()
    val how = when (repeat.unit) {
        RepeatUnit.HOURS -> every("hour", "hours")
        RepeatUnit.DAYS -> every("day", "days")
        RepeatUnit.WEEKS -> if (repeat.isWeekdays) "every weekday" else {
            val days = runCatching { repeat.weekdays() }.getOrDefault(repeat.days)
            every("week", "weeks") + " on " + days.joinToString(", ") { DayOfWeek.of(it).getDisplayName(TextStyle.SHORT, Locale.ROOT) }
        }
        RepeatUnit.MONTHS -> every("month", "months") + (day?.let { " on day $it" + if (it > 28) " (a shorter month's last day)" else "" }.orEmpty())
    }
    val end = listOfNotNull(
        repeat.left?.let { if (it == 0) "this is the last time" else "$it more time${if (it == 1) "" else "s"}" },
        repeat.until?.let { "until $it" },
    )
    return (listOf(how) + end).joinToString(", ")
}

internal class RemindMe(private val reminders: Reminders, private val zone: () -> ZoneId, private val now: () -> Long) : Tool {
    override val risk = ToolRisk.WRITE

    // It only posts a notification on this phone, to the user.
    override val defaultPolicy = ToolPolicy.ALLOW

    override val spec = ToolSpec(
        DeviceIntegrations.REMIND_ME,
        "Remind the user at a time with a Locus notification (Snooze and Done on it). Nothing runs when it fires: it just " +
            "shows the text. Give either at (the phone's local time, 2026-11-10T17:00) or in_minutes.",
        ObjectSchema()
            .string("text", "What to remind them of, as they'd want to read it (\"Call mum\").")
            .string("at", "When: 2026-11-10T17:00 in the phone's time zone, or with an offset.", required = false)
            .integer("in_minutes", "Or: this many minutes from now (1–525600).", required = false)
            // Optional, so a call without them is the one-off reminder it always was.
            .string(
                "repeat",
                "To repeat it: daily, weekdays (Monday to Friday), weekly, monthly (the same day of the month; a shorter " +
                    "month uses its last day) or hourly. The first time is at or in_minutes. Leave out for once.",
                required = false,
            )
            .integer("every", "With repeat: every this many days, weeks, months or hours (default 1; every 3 days is repeat daily, every 3).", required = false)
            .string("on_days", "With repeat weekly: the days, like mon,wed,fri (default: the first reminder's day).", required = false)
            .integer("times", "With repeat: stop after this many reminders in all (default: never).", required = false)
            .string("until", "With repeat: the last date one may be due, like 2026-12-31 (default: never).", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) = "Remind you: “${args.str("text").orEmpty().take(80)}”"

    override suspend fun execute(args: JsonObject): ToolResult {
        val text = args.str("text")?.trim()?.takeIf { it.isNotEmpty() } ?: throw ToolException("Give the reminder's text.")
        val (at, wallClock) = askedTime(args, zone(), now())
        val rule = repeatRule(args)
        val chat = currentCoroutineContext()[ToolCallContext]?.conversationId
        val reminder = try {
            reminders.add(text, at, chat, wallClock, rule)
        } catch (e: IllegalArgumentException) {
            throw ToolException(e.message ?: "Couldn't set the reminder.")
        }
        val notes = buildList {
            if (!reminders.canNotify()) add("Notifications for Locus are off, so it won't show until the user allows them (Settings → Phone and automation).")
            if (!reminders.exactTiming()) add("It may show up to about 10 minutes late, since exact alarms aren't allowed (Settings → Phone and automation).")
        }
        val repeats = reminder.repeat?.let { " It repeats ${repeatText(it)}." }.orEmpty()
        return ToolResult("Reminder set for ${reminderTime(reminder.at, zone())} (${zone().id}), id ${reminder.id.take(8)}.$repeats" + notes.joinToString("") { " $it" })
    }

    /** The repeat asked for, or null for a one-off; the extra arguments without repeat are refused, not ignored. */
    private fun repeatRule(args: JsonObject): ReminderRepeat? {
        val kind = args.str("repeat")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "none" && it != "once" }
        val every = args.int("every")
        val days = args.str("on_days")?.trim()?.takeIf { it.isNotEmpty() }
        val times = args.int("times")
        val until = args.str("until")?.trim()?.takeIf { it.isNotEmpty() }
        if (kind == null) {
            if (listOf(every, days, times, until).any { it != null }) throw ToolException("every, on_days, times and until go with repeat.")
            return null
        }
        val rule = ReminderRepeat(
            unit = repeatUnit(kind),
            every = every ?: 1,
            days = days?.let(::weekdayNumbers) ?: if (kind == "weekdays") ReminderRepeat.WEEKDAYS else emptyList(),
            count = times,
            until = until?.let(::isoDate),
        )
        (combinationProblem(kind, days, every) ?: Recurrence.problem(rule))?.let { throw ToolException(it) }
        return rule
    }

    private fun repeatUnit(kind: String): RepeatUnit = when (kind) {
        "hourly" -> RepeatUnit.HOURS
        "daily" -> RepeatUnit.DAYS
        "weekdays", "weekly" -> RepeatUnit.WEEKS
        "monthly" -> RepeatUnit.MONTHS
        else -> throw ToolException("repeat must be daily, weekdays, weekly, monthly or hourly.")
    }

    private fun combinationProblem(kind: String, days: String?, every: Int?): String? = when {
        days != null && kind != "weekly" -> "on_days goes with repeat weekly."
        kind == "weekdays" && every != null && every != 1 -> "weekdays repeats every week; use weekly with on_days for other weeks."
        else -> null
    }

    private fun isoDate(text: String): String =
        runCatching { LocalDate.parse(text).toString() }.getOrNull() ?: throw ToolException("until must be a date like 2026-12-31.")

    private fun weekdayNumbers(list: String): List<Int> = list.split(',', ' ', ';').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.map { word ->
        DayOfWeek.entries.firstOrNull { word.length >= 2 && it.name.lowercase().startsWith(word) }?.value
            ?: throw ToolException("on_days takes days like mon,wed,fri; \"$word\" isn't one.")
    }
}

/** The instant asked for with `at` or `in_minutes`, and the wall-clock time too when `at` has no offset. */
internal fun askedTime(args: JsonObject, zone: ZoneId, now: Long): Pair<Long, LocalDateTime?> {
    val minutes = args.int("in_minutes")
    val at = args.str("at")?.trim()?.takeIf { it.isNotEmpty() }
    val problem = when {
        (minutes == null) == (at == null) -> "Give either at or in_minutes."
        minutes != null && minutes !in 1..MAX_MINUTES_AHEAD -> "in_minutes must be 1–$MAX_MINUTES_AHEAD."
        else -> null
    }
    if (problem != null) throw ToolException(problem)
    if (minutes != null) return (now + minutes * MINUTE_MS) to null
    val local = runCatching { LocalDateTime.parse(at) }.getOrNull()
    val instant = local?.atZone(zone)?.toInstant()
        ?: runCatching { OffsetDateTime.parse(at).toInstant() }.getOrNull()
        ?: runCatching { Instant.parse(at) }.getOrNull()
        ?: throw ToolException("at must be a date-time like 2026-11-10T17:00 (the phone's time zone).")
    return instant.toEpochMilli() to local
}

/** A year. */
private const val MAX_MINUTES_AHEAD = 525_600
private const val MINUTE_MS = 60_000L

internal class RemindersList(private val reminders: Reminders, private val zone: () -> ZoneId) : Tool {
    override val risk = ToolRisk.READ

    override val spec = ToolSpec(
        DeviceIntegrations.REMINDERS_LIST,
        "List the user's Locus reminders still to come, with their ids.",
        ObjectSchema().build(),
    )

    override fun describe(args: JsonObject) = "Check your reminders"

    override suspend fun execute(args: JsonObject): ToolResult {
        val upcoming = reminders.current().filter { it.upcoming }
        if (upcoming.isEmpty()) return ToolResult("No reminders to come.")
        return ToolResult(
            "${upcoming.size} reminder${if (upcoming.size == 1) "" else "s"} to come (times in ${zone().id}):\n" +
                upcoming.joinToString("\n") { r ->
                    val repeats = r.repeat?.let { " · repeats ${repeatText(it)}" }.orEmpty()
                    "- ${reminderTime(r.at, zone())} · ${r.text}$repeats · id ${r.id.take(8)}"
                },
        )
    }
}

internal class ReminderCancel(private val reminders: Reminders, private val zone: () -> ZoneId) : Tool {
    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ASK

    override val spec = ToolSpec(
        DeviceIntegrations.REMINDER_CANCEL,
        "Cancel one of the user's Locus reminders by its id (from reminders_list or remind_me).",
        ObjectSchema()
            .string("id", "The reminder's id (its first 8 characters are enough).")
            // Optional: without it a repeating reminder is cancelled with every time to come, as before.
            .boolean("only_next", "For a repeating reminder: skip only its next time and keep the rest (default false: cancel them all).")
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) = ApprovalLineText(ApprovalPhrase.CANCEL_REMINDER)

    override suspend fun execute(args: JsonObject): ToolResult {
        val prefix = args.str("id")?.trim()?.lowercase()?.takeIf { it.length >= 4 } ?: throw ToolException("Give the reminder's id.")
        val matches = reminders.current().filter { it.id.lowercase().startsWith(prefix) }
        val one = when (matches.size) {
            0 -> throw ToolException("No reminder has id $prefix. reminders_list shows them.")
            1 -> matches.single()
            else -> throw ToolException("More than one reminder starts with $prefix; give more of the id.")
        }
        if (args.bool("only_next") == true) return skipNext(one)
        reminders.cancel(one.id)
        val all = if (one.repeat != null) " and every time after it" else ""
        return ToolResult("Cancelled the reminder “${one.text}” for ${reminderTime(one.at, zone())}$all.")
    }

    /** only_next: a repeating reminder's next time is skipped and the series goes on (or ends with it). */
    private suspend fun skipNext(one: Reminder): ToolResult {
        if (one.repeat == null) throw ToolException("That reminder doesn't repeat; cancel it without only_next.")
        val skipped = "Skipped the reminder “${one.text}” for ${reminderTime(one.at, zone())}"
        val after = reminders.skipNext(one.id)
        return ToolResult(if (after == null) "$skipped; that was its last time, so it has ended." else "$skipped; next time is ${reminderTime(after.at, zone())}.")
    }
}

/**
 * Puts back [reminder] as [Reminders.cancel] removed it (the Undo after cancelling one, #555): same id, text and time, and
 * its alarm again. A time that passed meanwhile fires at once. Nothing happens when one with its id is there.
 */
suspend fun Reminders.restore(reminder: Reminder) {
    var added = false
    settings.updateReminders { list ->
        if (list.any { it.id == reminder.id }) list else Reminders.prune(list + reminder, clock()).also { added = true }
    }
    if (added && reminder.upcoming) alarms.schedule(reminder)
}
