package dev.locus.feature.tasks

import dev.locus.core.model.Reminder
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskRunOutcome
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals

/** When the list's words change by themselves: each minute only while one of them can, else at midnight or when a time passes. */
class TaskClockTest {
    private val zone = ZoneId.of("Asia/Kathmandu")

    private fun at(day: Int, hour: Int, minute: Int = 0) = LocalDateTime.of(2026, 11, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private val now = at(6, 22)

    private fun next(relative: List<Long> = emptyList(), clocked: List<Long> = emptyList()) = SpokenTimes(relative, clocked).nextChange(RunClock(now, zone)) - now

    @Test
    fun `with only days to say, it is midnight here, or the time itself when that comes first`() {
        assertEquals(2 * HOUR, next())
        assertEquals(2 * HOUR, next(clocked = listOf(at(7, 7))))
        assertEquals(HOUR, next(clocked = listOf(at(6, 23), at(6, 21))))
        assertEquals(2 * HOUR, next(relative = listOf(at(3, 9), at(9, 9))))
    }

    @Test
    fun `minutes change by the minute, hours by the half hour`() {
        assertEquals(MINUTE - 20_000, next(relative = listOf(now - 5 * MINUTE - 20_000)))
        assertEquals(20_001, next(relative = listOf(now + 5 * MINUTE + 20_000)))
        assertEquals(20 * MINUTE, next(relative = listOf(now - 5 * HOUR - 10 * MINUTE)))
        assertEquals(10 * MINUTE + 1, next(relative = listOf(now + 5 * HOUR + 10 * MINUTE)))
    }

    @Test
    fun `only what the rows say counts`() {
        val task = ScheduledTask("daily", "Daily", "Look.", 1_440, enabled = true, lastRunAt = now - MINUTE, lastSummary = null)
        val daily = TaskItem(task, timeOfDay = 420, nextAt = at(7, 7))
        val hourly = TaskItem(task.copy(id = "hourly"), nextAt = now + HOUR)
        val failed = daily.copy(task = task.copy(id = "failed", lastOutcome = TaskRunOutcome.FAILED))
        val off = TaskItem(task.copy(id = "off", enabled = false), nextAt = now + HOUR)
        fun times(vararg tasks: TaskItem, reminders: List<Reminder> = emptyList(), open: List<String> = emptyList()) = SpokenTimes.of(tasks.toList(), reminders.filter { it.upcoming }.map { it.at }, open, now)
        assertEquals(SpokenTimes(emptyList(), listOf(at(7, 7))), times(daily, off))
        assertEquals(SpokenTimes(listOf(now - MINUTE), listOf(at(7, 7))), times(daily, open = listOf("daily")))
        assertEquals(SpokenTimes(listOf(now + HOUR), emptyList()), times(hourly))
        assertEquals(SpokenTimes(listOf(now - MINUTE), listOf(at(7, 7))), times(failed))
        assertEquals(SpokenTimes(listOf(now + HOUR), emptyList()), times(reminders = listOf(Reminder("r", "Call", now + HOUR), Reminder("s", "Shown", now + HOUR, shownAt = now))))
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
