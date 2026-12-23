package dev.locus.core.data.tasks

import android.content.SharedPreferences
import dev.locus.core.model.TaskConditions
import dev.locus.core.testing.FakeTaskWork
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A restore stops every scheduled run and sets the schedules up again at the next start. The time of day each daily
 * task runs at lives only in [TaskTimes], which a backup doesn't carry: it has to survive both steps.
 */
class RestoreKeepsTimesTest {
    private val prefs = MemoryPrefs()
    private val queue = RecordingQueue()
    private val times = lazy { TaskTimes(prefs) }
    private val slots = TaskTimesSlots(times)

    private fun repository(g: TestGraph) = TaskRepository(
        g.database.scheduledTaskDao, g.database.triggerEventDao, WorkManagerTaskWork(g.context, times, queue), g.secrets, slots,
    )

    private val sevenAm = 7 * 60

    @Test
    fun `a daily task keeps its time of day through the restore's cancel and the reschedule`() = runTest {
        val g = TestGraph(backgroundScope)
        val tasks = repository(g)
        val id = tasks.create("Morning", "Brief me", 1_440, firstRunMinuteOfDay = sevenAm)
        assertEquals(sevenAm, slots.dailySlot(id)?.minuteOfDay)

        tasks.cancelAllScheduled()
        assertEquals(sevenAm, slots.dailySlot(id)?.minuteOfDay, "cancelling for the restore keeps the time")
        assertTrue(queue.cancelledTags.isNotEmpty())

        queue.dailyRuns.clear()
        tasks.rescheduleAll()
        assertEquals(sevenAm, slots.dailySlot(id)?.minuteOfDay)
        // The run is enqueued at 07:00 again, not on a plain 24 hour period.
        assertEquals(listOf(id to sevenAm), queue.dailyRuns.map { it.first to it.second })
        assertTrue(queue.periodic.isEmpty(), "no plain period was enqueued: ${queue.periodic}")
    }

    @Test
    fun `a paused task's kept time survives and is used when it is turned on again`() = runTest {
        val g = TestGraph(backgroundScope)
        val tasks = repository(g)
        val id = tasks.create("Morning", "Brief me", 1_440, firstRunMinuteOfDay = sevenAm)
        tasks.setEnabled(id, false)
        times.value.keepTime(id, sevenAm)

        tasks.cancelAllScheduled()
        tasks.rescheduleAll()
        assertEquals(sevenAm, slots.dailySlot(id)?.minuteOfDay)

        queue.dailyRuns.clear()
        tasks.setEnabled(id, true)
        assertEquals(sevenAm, queue.dailyRuns.single().second)
    }

    @Test
    fun `times of tasks the database no longer has are forgotten after the reschedule, not before`() = runTest {
        val g = TestGraph(backgroundScope)
        val tasks = repository(g)
        val kept = tasks.create("Morning", "Brief me", 1_440, firstRunMinuteOfDay = sevenAm)
        val gone = tasks.create("Evening", "Wrap up", 1_440, firstRunMinuteOfDay = 20 * 60)
        // The restored database has no "Evening": its row is gone, but nothing recorded for it was dropped yet.
        g.database.scheduledTaskDao.delete(gone)
        times.value.setCheckDue(gone, 5)

        tasks.cancelAllScheduled()
        assertEquals(20 * 60, slots.dailySlot(gone)?.minuteOfDay)

        tasks.rescheduleAll()
        assertNull(slots.dailySlot(gone))
        assertNull(times.value.planned(gone))
        assertNull(times.value.checkDue(gone))
        assertEquals(sevenAm, slots.dailySlot(kept)?.minuteOfDay)
    }

    @Test
    fun `the reschedule re-applies the stored time with no requested one`() {
        val now = Instant.parse("2026-03-10T12:00:00Z")
        val (at, due) = TaskTiming.dailyRun(1_440, requested = null, stored = sevenAm, planned = null, now = now, zone = java.time.ZoneOffset.UTC)!!
        assertEquals(sevenAm, at)
        assertEquals(Instant.parse("2026-03-11T07:00:00Z"), due)
    }

    @Test
    fun `the fake keeps times through a cancel too, and prunes on request`() {
        val fake = FakeTaskWork()
        fake.schedule("a", 1_440, TaskConditions(), timeOfDay = sevenAm)
        fake.schedule("b", 1_440, TaskConditions(), timeOfDay = sevenAm)
        fake.cancelAllWork()
        assertEquals(mapOf("a" to sevenAm, "b" to sevenAm), fake.timesOfDay)
        fake.cancelAllWork(forgetTimesExcept = setOf("a"))
        assertEquals(mapOf("a" to sevenAm), fake.timesOfDay)
    }
}

/** What the real schedule asked WorkManager for. */
private class RecordingQueue : TaskQueue {
    val dailyRuns = mutableListOf<Triple<String, Int, Instant>>()
    val periodic = mutableListOf<String>()
    val cancelledTags = mutableListOf<String>()

    override fun enqueueDaily(taskId: String, minuteOfDay: Int, due: Instant, now: Instant, conditions: TaskConditions) {
        dailyRuns += Triple(taskId, minuteOfDay, due)
    }

    override fun enqueuePeriodic(taskId: String, intervalMinutes: Long, conditions: TaskConditions, initialDelayMillis: Long) {
        periodic += taskId
    }

    override fun cancelUnique(name: String) = Unit

    override fun cancelTagged(tag: String) {
        cancelledTags += tag
    }

    // Nothing here is ever enqueued for real: no work exists to be asked about.
    override suspend fun state(id: java.util.UUID): androidx.work.WorkInfo.State? = null

    override suspend fun unfinished(name: String): List<java.util.UUID> = emptyList()

    override suspend fun unfinishedCount(names: List<String>): Int = 0
}

/** SharedPreferences in memory (the unit tests have no Android framework). */
internal class MemoryPrefs : SharedPreferences {
    private val map = linkedMapOf<String, Any>()

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
    override fun getString(key: String, defValue: String?): String? = map[key] as String? ?: defValue
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String, defValue: Int): Int = map[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long): Long = map[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = map[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as Boolean? ?: defValue
    override fun contains(key: String): Boolean = key in map
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val puts = linkedMapOf<String, Any?>()
        private var clear = false

        private fun put(key: String, value: Any?) = apply { puts[key] = value }
        override fun putString(key: String, value: String?) = put(key, value)
        override fun putStringSet(key: String, values: MutableSet<String>?) = put(key, values)
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        override fun remove(key: String) = put(key, null)
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            if (clear) map.clear()
            puts.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
        }
    }
}
