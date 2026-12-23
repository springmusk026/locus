package dev.locus.core.data.tasks

import java.text.DateFormat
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

/** The numbers in a short date and time: day, month, year, hour, minute. A locale may join or drop one. */
private const val RUN_DATE_NUMBERS = 4

private val NOT_NUMBER = Regex("[^\\p{Nd}]+")
private val NOT_WORD = Regex("[^\\p{L}\\p{M}]+")

/**
 * Whether [title] ends in a date and time as a run writes it ("Scheduled: Inbox · 12/1/26, 9:00 AM"): after the last
 * " · ", numbers, and no word but those a short date has in [locale] or in English ("AM", "da manhã"). False when
 * unsure, for example for a run made in a language used before: a chat kept too long is no harm.
 */
fun hasRunDate(title: String, locale: Locale = Locale.getDefault()): Boolean {
    val end = title.substringAfterLast(" · ", missingDelimiterValue = "")
    if (end.split(NOT_NUMBER).count { it.isNotEmpty() } < RUN_DATE_NUMBERS) return false
    val words = end.split(NOT_WORD).filter { it.isNotEmpty() }
    return words.isEmpty() || dateWords(locale).containsAll(words) || dateWords(Locale.ENGLISH).containsAll(words)
}

/** Every word [locale]'s short date and time can have: its day periods, and a month's name where it writes one. */
private fun dateWords(locale: Locale): Set<String> {
    val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
    val day = LocalDateTime.of(2026, 1, 1, 0, 0)
    val times = (0L until 24L).map(day::plusHours) + (1L until 12L).map(day::plusMonths)
    return times.flatMapTo(HashSet()) { at ->
        format.format(Date.from(at.atZone(ZoneId.systemDefault()).toInstant())).split(NOT_WORD).filter { it.isNotEmpty() }
    }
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
