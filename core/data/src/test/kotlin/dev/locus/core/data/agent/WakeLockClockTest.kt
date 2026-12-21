package dev.locus.core.data.agent

import org.junit.Test
import kotlin.test.assertEquals

/**
 * A wall clock that is wrong for a while doesn't delete the day's real wake-lock time (#746, docs/design/stay-awake.md):
 * on the same boot an entry's age comes from the elapsed clock, and other entries are kept until they are a week away.
 */
class WakeLockClockTest {
    private class MemoryStore : WakeLockLedgerStore {
        var text = ""
        var pending = ""
        override fun read() = text
        override fun readPending() = pending
        override fun write(value: String, pending: String) {
            text = value
            this.pending = pending
        }
    }

    private val hour = 60 * 60 * 1000L
    private val minute = 60 * 1000L
    private val day = 24 * hour
    private val store = MemoryStore()
    private var now = 100 * day
    private var elapsed = 5 * hour
    private var boot: Int? = null
    private fun budget() = WakeLockBudget(store, bootCount = { boot }, elapsedRealtime = { elapsed }) { now }

    /** Moves both clocks on by [ms], as time passes. */
    private fun pass(ms: Long) {
        now += ms
        elapsed += ms
    }

    @Test
    fun `a record while the clock is a day behind keeps the day's use for when it is right again`() {
        val budget = budget()
        budget.record(80 * minute)
        // A phone that starts before network time, or a bad network time: a trigger check records meanwhile.
        now -= day
        budget.record(minute)
        now += day
        assertEquals(80 * minute, budget.usedMs(now))
        assertEquals(80 * minute, budget().usedMs(now), "and in a new process")
    }

    @Test
    fun `a record while the clock is a day ahead keeps the day's use for when it is right again`() {
        val budget = budget()
        budget.record(80 * minute)
        now += day + hour
        budget.record(minute)
        now -= day + hour
        pass(2 * minute)
        assertEquals(80 * minute, budget.usedMs(now))
    }

    @Test
    fun `on the same boot the elapsed clock gives an entry's age, whatever the wall clock says`() {
        boot = 7
        val budget = budget()
        budget.record(80 * minute)
        pass(minute)
        now -= day
        assertEquals(80 * minute, budget.usedMs(now), "counted while the clock is behind")
        budget.record(minute)
        now += day
        // Both count. They don't join: the wall clock jumped a day between them, and each keeps its own reading.
        assertEquals(81 * minute, budget.usedMs(now))
        assertEquals(2, store.text.split(';').size)
        assertEquals(81 * minute, budget().usedMs(now), "and in a new process on the same boot")
    }

    @Test
    fun `on the same boot an entry counts for 24 real hours and then goes`() {
        boot = 7
        val budget = budget()
        budget.record(80 * minute)
        pass(22 * hour)
        now -= 3 * day
        assertEquals(80 * minute, budget.usedMs(now))
        now += 6 * day
        assertEquals(80 * minute, budget.usedMs(now), "a clock days ahead doesn't age it")
        pass(3 * hour)
        assertEquals(0, budget.usedMs(now))
        budget.record(minute)
        assertEquals(1, store.text.split(';').size, "dropped from storage at the next record")
    }

    @Test
    fun `a clock put back a few minutes on the same boot counts all the time held`() {
        boot = 7
        val budget = budget()
        budget.record(30 * minute)
        now -= 5 * minute
        assertEquals(30 * minute, budget.usedMs(now))
        pass(10 * minute)
        budget.record(10 * minute)
        assertEquals(40 * minute, budget.usedMs(now))
        assertEquals(1, store.text.split(';').size)
    }

    @Test
    fun `an entry from an earlier boot is kept by the wall clock`() {
        boot = 7
        budget().record(80 * minute)
        // A reboot that comes up with the clock a day behind.
        boot = 8
        elapsed = 10_000
        now -= day
        val budget = budget()
        assertEquals(0, budget.usedMs(now))
        budget.record(minute)
        now += day
        // The minute is anchored on this boot: it ended just now, whatever the clock read then.
        assertEquals(81 * minute, budget.usedMs(now))
    }

    @Test
    fun `wall-only entries go once they lie more than a week either side of now`() {
        store.text = "${now - 8 * day}:${minute};${now - 6 * day}:${minute};${now + 6 * day}:${minute};${now + 8 * day + hour}:${minute}"
        budget().record(minute)
        assertEquals("${now - 6 * day}:${minute};${now + 6 * day}:${minute};${now}:${minute}", store.text)
    }

    @Test
    fun `an old ledger without anchors reads as wall-only, and doesn't merge with an anchored stretch`() {
        store.text = "${now - 30_000}:${30 * minute}"
        boot = 7
        val budget = budget()
        assertEquals(30 * minute, budget.usedMs(now))
        budget.record(minute)
        val parts = store.text.split(';')
        assertEquals(listOf("${now - 30_000}:${30 * minute}", "${now}:${minute}:${elapsed}:7"), parts)
        assertEquals(31 * minute, budget.usedMs(now))
    }

    @Test
    fun `a damaged anchor drops the entry`() {
        store.text = "${now}:${minute}:x:7;${now}:${minute}:5:99999999999;${now}:${minute}:5"
        assertEquals(0, budget().usedMs(now))
    }

    @Test
    fun `a record under a wrong clock doesn't rewrite the entries recorded under a right one`() {
        boot = 7
        val budget = budget()
        budget.record(60 * minute)
        val saved = store.text
        pass(minute)
        now -= day
        budget.record(minute)
        assertEquals(saved, store.text.split(';').first(), "the 60 minutes keep their recorded end")
        // A reboot before the next record, with the clock right again: the entries are wall-only now.
        boot = 8
        elapsed = 10_000
        now += day
        assertEquals(60 * minute, budget().usedMs(now))
    }

    @Test
    fun `the same with the clock a day ahead, and no use shows up tomorrow`() {
        boot = 7
        val budget = budget()
        budget.record(60 * minute)
        pass(minute)
        now += day
        budget.record(minute)
        boot = 8
        elapsed = 10_000
        now -= day
        val next = budget()
        assertEquals(60 * minute, next.usedMs(now))
        // A day later only the minute recorded while the clock was ahead shows: the 60 minutes left with their day.
        assertEquals(minute, next.usedMs(now + day))
    }

    @Test
    fun `a recovered stretch that ended before stored entries is placed and joined by its end`() {
        boot = 7
        val start = now
        budget().begin(10 * minute)
        pass(3 * minute)
        // The process dies here; Android recorded the death. Two entries are stored meanwhile: one from 2 to 4
        // minutes after the start, overlapping the dead stretch by a minute, and a later one.
        val exit = now
        val pendingNote = store.pending
        store.pending = ""
        pass(minute)
        val live = budget()
        live.record(2 * minute)
        pass(27 * minute)
        live.record(minute)
        store.pending = pendingNote
        val next = WakeLockBudget(store, bootCount = { boot }, elapsedRealtime = { elapsed }, exitTimes = { listOf(exit) }) { now }
        // 3 + 2 - 1 shared, joined to the first entry, not added after the last; and the later minute.
        assertEquals(5 * minute, next.usedMs(now))
        assertEquals(listOf("${start + 4 * minute}:${4 * minute}", "${now}:${minute}"), store.text.split(';').map { it.split(':').take(2).joinToString(":") })
    }

    @Test
    fun `a recovered stretch far before the stored entries goes before them`() {
        val start = now
        budget().begin(10 * minute)
        val pendingNote = store.pending
        store.pending = ""
        pass(hour)
        budget().record(minute)
        store.pending = pendingNote
        val next = WakeLockBudget(store, bootCount = { boot }, elapsedRealtime = { elapsed }, exitTimes = { listOf(start + 2 * minute) }) { now }
        assertEquals(3 * minute, next.usedMs(now))
        assertEquals(listOf("${start + 2 * minute}:${2 * minute}", "${now}:${minute}"), store.text.split(';'))
    }
}
