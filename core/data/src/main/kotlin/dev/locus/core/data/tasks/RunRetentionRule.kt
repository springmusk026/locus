package dev.locus.core.data.tasks

import java.text.DateFormat
import java.text.SimpleDateFormat
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/**
 * One run chat of a task as the retention rule sees it. [touched]: the user made it theirs (pinned, locked, replied in
 * it) or it waits for them (an approval, a question, a proposal Needs you still shows, failed ones too): never deleted and not counted.
 * [inFlight]: never deleted, but counted, since it is one of the newest runs when it counts: a run is writing to it
 * now, or a task points at it as its last result (an unread result stays, and takes no slot once it is old).
 */
data class RunChat(val id: String, val touched: Boolean, val inFlight: Boolean)

/**
 * What a task's retention deletes (docs/design/scheduled-runs.md, "Run chats"): of its run chats [newestFirst], the
 * untouched ones past the newest [keep] untouched ones. [keep] 0 (or less) keeps every run chat.
 */
fun runChatsToDelete(newestFirst: List<RunChat>, keep: Int): List<String> {
    if (keep <= 0) return emptyList()
    var kept = 0
    val out = ArrayList<String>()
    for (chat in newestFirst) {
        when {
            chat.touched -> Unit
            kept < keep -> kept++
            !chat.inFlight -> out += chat.id
        }
    }
    return out
}

private val NUMBER = Regex("\\p{Nd}+")

/** Any kind of space: Android has changed which one it writes before "AM". */
private val SPACE = Regex("[\\s\\u00A0\\u202F\\u2009]+")

/**
 * Whether [title] ends in a date and time as a run writes it ("Scheduled: Inbox · 12/1/26, 9:00 AM"): what follows the
 * last " · " has the shape a short date and time has in [locale] or in English, with nothing added. False when unsure,
 * for example for a run made in a language used before: a chat kept too long is no harm.
 */
fun hasRunDate(title: String, locale: Locale = Locale.getDefault()): Boolean = RunTitles(locale).dated(title)

/**
 * The names runs give their chats, read back (#856): "Scheduled: <task> · <date>" or "Event: <task> · <date>". Made once
 * for many chats: the date shapes of [locale] and English are worked out once.
 */
internal class RunTitles(locale: Locale = Locale.getDefault()) {
    private val shapes by lazy { dateShapes(locale) + dateShapes(Locale.ENGLISH) }

    /** See [hasRunDate]. */
    fun dated(title: String): Boolean = isRunDate(title.substringAfterLast(SEPARATOR, missingDelimiterValue = ""))

    /**
     * Whether [title] starts as a run's but isn't what a run of the task named [task] wrote, to the letter: something
     * was added or changed between the task's name and the date, in the date or after it. True when unsure (the task was
     * renamed or is gone, null; the run was made in another language).
     */
    fun changed(title: String, task: String?): Boolean {
        val rest = PREFIXES.firstOrNull(title::startsWith)?.let(title::removePrefix) ?: return false
        return task == null || !rest.startsWith(task + SEPARATOR) || !isRunDate(rest.removePrefix(task + SEPARATOR))
    }

    /**
     * Whether a chat still linked to its task has a name Locus gave it: a run's, or an automatic title (which doesn't
     * start as a run's). A rename by the user unlinks the chat, and the upgrade to database v25 linked only names that
     * start as a run's, so only those can be the user's.
     */
    fun namedByLocus(title: String): Boolean = PREFIXES.none(title::startsWith) || dated(title)

    private fun isRunDate(text: String): Boolean = shape(text).let { it.isNotEmpty() && it in shapes }

    private companion object {
        const val SEPARATOR = " · "

        /** As `ScheduledRun` writes them, in every language. */
        val PREFIXES = listOf("Scheduled: ", "Event: ")
    }
}

/** [text] with each number as one 0 and each space alike: "12/1/26, 9:00 AM" is "0/0/0, 0:0 AM". */
private fun shape(text: String) = text.replace(NUMBER, "0").replace(SPACE, " ")

/**
 * The shapes [locale]'s short date and time takes over a day and a year (day periods, and month names where it has them),
 * with a 12-hour and a 24-hour clock: Android writes the one set on the phone, which can change after a run.
 */
private fun dateShapes(locale: Locale): Set<String> {
    val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
    val day = LocalDateTime.of(2026, 1, 1, 0, 0)
    val times = (0L until 24L).map(day::plusHours) + (1L until 12L).map(day::plusMonths)
    val dates = times.map { Date.from(it.atZone(ZoneId.systemDefault()).toInstant()) }
    val formats = listOf(format) + (format as? SimpleDateFormat)?.let { f -> otherClock(f.toPattern()).map { SimpleDateFormat(it, locale) } }.orEmpty()
    return formats.flatMapTo(HashSet()) { f -> dates.map { shape(f.format(it)) } }
}

private val DAY_PERIOD = Regex("[\\s\\u00A0\\u202F\\u2009]*[aB]+[\\s\\u00A0\\u202F\\u2009]*")
private val TIME = Regex("[Hk]+[^A-Za-z']*m+")

/** [pattern] with the other clock: without its day period, or with one after or before the time, as locales write it. */
private fun otherClock(pattern: String): List<String> = when {
    'h' in pattern || 'K' in pattern -> listOf(pattern.replace(DAY_PERIOD, " ").trim().replace('h', 'H').replace('K', 'H'))
    else -> TIME.find(pattern)?.let { time ->
        val twelve = time.value.replace('H', 'h').replace('k', 'h')
        listOf("$twelve a", "a $twelve", "a$twelve").map { pattern.replaceRange(time.range, it) }
    }.orEmpty()
}

/** The choices the task sheet offers for [dev.locus.core.model.ScheduledTask.keepRuns]: the last 10, 50 or 200, or all (0). */
object KeepRuns {
    const val FEW = 10
    const val DEFAULT = dev.locus.core.model.ScheduledTask.KEEP_RUNS_DEFAULT
    const val MANY = 200
    const val ALL = 0
    val CHOICES = listOf(FEW, DEFAULT, MANY, ALL)

    /** The choice the sheet shows for [keepRuns]: itself, or [DEFAULT] for a value it doesn't offer (a newer version's, say). */
    fun offered(keepRuns: Int): Int = keepRuns.takeIf { it in CHOICES } ?: DEFAULT
}
