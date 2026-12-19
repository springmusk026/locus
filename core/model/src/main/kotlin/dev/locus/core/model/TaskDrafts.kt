package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A scheduled task the agent proposed with [TaskDrafts.TOOL], as the chat's card shows it and the task sheet
 * opens on (docs/design/scheduled-runs.md, "From a chat"). Nothing is created from it until the user saves
 * the sheet. [intervalMinutes] is one of [ScheduleIntervals.all]; [timeOfDay] is minutes after local
 * midnight, only for whole-day periods (daily, weekly), null to start right after saving.
 */
data class TaskProposal(val name: String, val prompt: String, val intervalMinutes: Long, val timeOfDay: Int?)

/** task_draft: the agent proposes a scheduled task; the user reviews it on the task sheet and saves it there. */
object TaskDrafts {
    const val TOOL = "task_draft"

    const val MAX_NAME = 60
    const val MAX_PROMPT = 4_000

    /** The values the model passes as `repeat`, each one of the task sheet's [ScheduleIntervals]. */
    val REPEATS: Map<String, ScheduleInterval> = linkedMapOf(
        "hourly" to ScheduleIntervals.HOURLY,
        "every_6_hours" to ScheduleIntervals.SIX_HOURS,
        "daily" to ScheduleIntervals.DAILY,
        "weekly" to ScheduleIntervals.WEEKLY,
    )

    private val BREAKS = Regex("[\\p{Cc}\\s]+")

    private val CLOCK = Regex("""^([01]?\d|2[0-3]):([0-5]\d)$""")

    /** "07:30" (24-hour, the hour may have one digit) as minutes after midnight; null when it isn't such a time. */
    fun timeOf(text: String?): Int? {
        val m = CLOCK.matchEntire(text?.trim().orEmpty()) ?: return null
        return m.groupValues[1].toInt() * MINUTES_PER_HOUR + m.groupValues[2].toInt()
    }

    /** Whether a period of [intervalMinutes] is whole days, so it can run at a time of day. */
    fun onDays(intervalMinutes: Long): Boolean = intervalMinutes > 0 && intervalMinutes % DAY_MINUTES == 0L

    /** [text] on one line: every run of spaces, line breaks and control characters becomes one space, and the ends are trimmed. */
    fun oneLine(text: String): String = text.replace(BREAKS, " ").trim()

    /**
     * A stored task_draft call's [argumentsJson] as the card shows it, read leniently: the call already ran, so a
     * repeat it doesn't know falls back to [ScheduleIntervals.DEFAULT], a time that isn't one (or one on an
     * hourly period) is left out, and the name is put on one line. Null when there's no name or prompt to show.
     */
    fun call(argumentsJson: String): TaskProposal? {
        val args = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
        fun str(k: String) = (args?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        val name = str("name")?.let(::oneLine)?.take(MAX_NAME)?.trim()?.takeIf { it.isNotEmpty() }
        val prompt = str("prompt")?.take(MAX_PROMPT)?.takeIf { it.isNotEmpty() }
        val interval = (REPEATS[str("repeat")?.lowercase()] ?: ScheduleIntervals.DEFAULT).minutes
        return if (name == null || prompt == null) null else TaskProposal(name, prompt, interval, timeOf(str("at"))?.takeIf { onDays(interval) })
    }

    private const val MINUTES_PER_HOUR = 60
    private const val DAY_MINUTES = 1_440L
}
