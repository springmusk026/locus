package dev.locus.core.data.tasks

import androidx.work.WorkInfo
import dev.locus.core.model.TaskConditions
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.test.assertEquals

/** Editing a weekly task's title after a move to another zone keeps the weekday it runs on (#854). */
class EditKeepsWeekdayTest {
    private val prefs = MemoryPrefs()
    private val queue = DailyRunsQueue()
    private val times = lazy { TaskTimes(prefs) }
    private val newYork = ZoneId.of("America/New_York")
    private val paris = ZoneId.of("Europe/Paris")
    private val seven = 7 * 60

    private fun at(zone: ZoneId, d: Int, h: Int) = ZonedDateTime.of(2026, 5, d, h, 0, 0, 0, zone).toInstant()

    @Test
    fun `a title-only edit in Paris keeps a New York task on its Sunday`() = runTest {
        val g = TestGraph(backgroundScope)
        val work = WorkManagerTaskWork(g.context, times, queue)
        val tasks = TaskRepository(g.database.scheduledTaskDao, g.database.triggerEventDao, work, g.secrets, TaskTimesSlots(times))
        // Made on Saturday 2 May in New York: its first run is Sunday at 07:00 there.
        work.zone = { newYork }
        work.clock = { at(newYork, 2, 12).toEpochMilli() }
        val id = tasks.create("Weekly review", "Look back", 10_080, firstRunMinuteOfDay = seven)
        assertEquals(at(newYork, 3, 7), queue.dailyRuns.last().third)
        // It ran that Sunday, and TaskWorker enqueued the next Sunday's.
        val due = TaskTiming.next(seven, 7, at(newYork, 3, 7), at(newYork, 3, 7).plusSeconds(300), newYork)
        times.value.setDaily(id, seven, due.toEpochMilli())

        // On Tuesday 5 May in Paris, only the title changes.
        work.zone = { paris }
        work.clock = { at(paris, 5, 12).toEpochMilli() }
        queue.dailyRuns.clear()
        assertEquals(true, tasks.update(id, "Sunday review", "Look back", 10_080, TaskConditions(), timeOfDay = seven))
        val (taskId, minute, next) = queue.dailyRuns.single()
        assertEquals(id to seven, taskId to minute)
        assertEquals("2026-05-10T07:00", next.atZone(paris).toLocalDateTime().toString())
        assertEquals(next.toEpochMilli(), times.value.planned(id))
    }
}

/** The daily runs the real schedule asked WorkManager for; the rest is ignored. */
private class DailyRunsQueue : TaskQueue {
    val dailyRuns = mutableListOf<Triple<String, Int, Instant>>()

    override fun enqueueDaily(taskId: String, minuteOfDay: Int, due: Instant, now: Instant, conditions: TaskConditions) {
        dailyRuns += Triple(taskId, minuteOfDay, due)
    }

    override fun enqueuePeriodic(taskId: String, intervalMinutes: Long, conditions: TaskConditions, initialDelayMillis: Long) = Unit

    override fun cancelUnique(name: String) = Unit

    override fun cancelTagged(tag: String) = Unit

    override suspend fun state(id: UUID): WorkInfo.State? = null

    override suspend fun unfinished(name: String): List<UUID> = emptyList()

    override suspend fun unfinishedCount(names: List<String>): Int = 0
}
