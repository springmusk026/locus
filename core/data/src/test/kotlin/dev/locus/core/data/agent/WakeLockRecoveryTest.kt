package dev.locus.core.data.agent

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wake-lock time a killed process never recorded (#717, docs/design/stay-awake.md): a stretch is noted as pending when
 * it begins, and the next process to load the ledger counts it. A new [WakeLockBudget] on the same store is a new process.
 */
class WakeLockRecoveryTest {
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
    private val cap = 10 * minute
    private val store = MemoryStore()
    private var now = 100 * hour
    private var elapsed = 5 * hour
    private var boot: Int? = 7
    private var exits = emptyList<Long>()
    private fun budget() = WakeLockBudget(store, bootCount = { boot }, elapsedRealtime = { elapsed }, exitTimes = { exits }) { now }

    /** The ledger as `end:duration` parts, without the elapsed-clock anchors (#746). */
    private fun wall() = store.text.split(';').joinToString(";") { it.split(':').take(2).joinToString(":") }

    /** Moves both clocks on by [ms], as time passes without a reboot. */
    private fun pass(ms: Long) {
        now += ms
        elapsed += ms
    }

    @Test
    fun `a stretch whose process was killed counts once at the next start`() {
        val start = now
        assertNotNull(budget().begin(cap))
        assertEquals(1, decodePending(store.pending).size, "noted when it begins")
        pass(3 * minute)
        val next = budget()
        assertEquals(3 * minute, next.usedMs(now))
        assertEquals("", store.pending, "taken from the store")
        assertEquals("${start + 3 * minute}:${3 * minute}", wall())
        assertEquals(3 * minute, budget().usedMs(now), "a third process doesn't count it again")
        assertEquals(3 * minute, next.used.value)
    }

    @Test
    fun `a stretch counts at most its cap`() {
        budget().begin(cap)
        pass(25 * minute)
        assertEquals(cap, budget().usedMs(now))
    }

    @Test
    fun `a stretch that ended normally leaves nothing to recover`() {
        val budget = budget()
        val token = budget.begin(cap)
        pass(2 * minute)
        budget.end(token, 2 * minute)
        assertEquals("", store.pending, "dropped in the same write as the record")
        assertEquals("${now}:${2 * minute}", wall())
        pass(20 * minute)
        assertEquals(2 * minute, budget().usedMs(now))
    }

    @Test
    fun `an end with no time still drops the note`() {
        val budget = budget()
        val token = budget.begin(cap)
        assertEquals(1, decodePending(store.pending).size)
        budget.end(token, 0)
        assertEquals("", store.pending)
        assertEquals(0, budget().usedMs(now))
    }

    @Test
    fun `a stretch still running in this process isn't recovered by it`() {
        val budget = budget()
        budget.begin(cap)
        pass(3 * minute)
        assertEquals(0, budget.usedMs(now))
        budget.record(minute)
        assertEquals(1, decodePending(store.pending).size, "a record keeps the note")
    }

    @Test
    fun `beginning loads first, so a dead process's stretches are recovered and this one's is kept`() {
        budget().begin(cap)
        pass(4 * minute)
        val budget = budget()
        val token = budget.begin(cap)
        val left = decodePending(store.pending)
        assertEquals(listOf(token), left.map { it.id }, "only this process's stretch is pending")
        assertEquals(4 * minute, budget.usedMs(now))
    }

    @Test
    fun `building it reads nothing, pending notes included`() {
        var reads = 0
        val counting = object : WakeLockLedgerStore {
            override fun read(): String { reads++; return "" }
            override fun readPending(): String { reads++; return "" }
            override fun write(value: String, pending: String) = Unit
        }
        WakeLockBudget(counting, bootCount = { boot }, elapsedRealtime = { elapsed }) { now }
        assertEquals(0, reads)
    }

    @Test
    fun `on the same boot the time comes from the elapsed clock when the wall clock moved forward`() {
        budget().begin(cap)
        pass(3 * minute)
        now += 5 * hour
        assertEquals(3 * minute, budget().usedMs(now))
        // It ended just now by the elapsed clock: on today's wall clock, now.
        assertEquals("${now}:${3 * minute}", wall())
    }

    @Test
    fun `on the same boot the time comes from the elapsed clock when the wall clock went back`() {
        val start = now
        budget().begin(cap)
        pass(30 * minute)
        now -= 2 * hour
        val next = budget()
        // The arm ran out 20 minutes ago by the elapsed clock: it ends then on today's wall clock, so it counts now.
        assertEquals(cap, next.usedMs(now), "the elapsed time, capped, counts at once")
        assertEquals("${now - 20 * minute}:${cap}", wall(), "ending as long ago as the elapsed clock says")
        assertEquals("", store.pending)
    }

    @Test
    fun `after a reboot the wall-clock gap bounds it`() {
        val start = now
        budget().begin(cap)
        boot = 8
        elapsed = 1_000
        now += 4 * minute
        assertEquals(4 * minute, budget().usedMs(now))
        assertEquals("${start + 4 * minute}:${4 * minute}", wall())
    }

    @Test
    fun `after a reboot a long gap counts only the cap`() {
        budget().begin(cap)
        boot = 8
        elapsed = 1_000
        now += 2 * hour
        assertEquals(cap, budget().usedMs(now))
    }

    @Test
    fun `after a reboot a wall clock behind the start counts nothing`() {
        budget().begin(cap)
        assertEquals(1, decodePending(store.pending).size)
        boot = 8
        elapsed = 50 * hour
        now -= minute
        assertEquals(0, budget().usedMs(now + hour))
        assertEquals("", store.pending)
        assertEquals("", wall())
    }

    @Test
    fun `an unknown boot count at the start is treated as a reboot`() {
        boot = null
        budget().begin(cap)
        boot = 7
        elapsed += 30 * minute
        now += 2 * minute
        assertEquals(2 * minute, budget().usedMs(now), "the wall-clock gap, not the elapsed one")
    }

    @Test
    fun `an unknown boot count now is treated as a reboot`() {
        budget().begin(cap)
        boot = null
        elapsed += 30 * minute
        now += 2 * minute
        assertEquals(2 * minute, budget().usedMs(now))
    }

    @Test
    fun `a boot count that can't be read counts as unknown`() {
        val failing = WakeLockBudget(store, bootCount = { error("no setting") }, elapsedRealtime = { elapsed }) { now }
        failing.begin(cap)
        assertEquals(null, decodePending(store.pending).single().bootCount)
    }

    @Test
    fun `recovered stretches merge like recorded ones`() {
        val budget = budget()
        budget.begin(cap)
        pass(2 * minute)
        budget.begin(cap)
        pass(3 * minute)
        // The second (3 minutes) lies inside the first (5 minutes): counted once (#748).
        assertEquals(5 * minute, budget().usedMs(now))
        assertEquals(1, wall().split(';').size, "overlapping stretches are one entry")
    }

    @Test
    fun `malformed pending notes are dropped`() {
        val good = PendingStretch(9, now, elapsed, 7, cap)
        store.pending = "garbage;1:2:3;x:y:z:w:v:u;1:2:3::0:0;1:2:3:q:5:5;1:2:3::5;;" + encodePending(listOf(good))
        pass(minute)
        assertEquals(minute, budget().usedMs(now))
        assertEquals("", store.pending)
    }

    @Test
    fun `pending notes round-trip, with an unknown boot count`() {
        val stretches = listOf(PendingStretch(1, 2, 3, null, 4), PendingStretch(5, -6, 7, 8, 9, 2))
        assertEquals(stretches, decodePending(encodePending(stretches)))
        assertTrue(decodePending("").isEmpty())
    }

    @Test
    fun `on the same boot a wall clock corrected forward after the start places the end now (R2)`() {
        // The phone started with its clock two days behind; network time put it right while the arm was held.
        now -= 2 * 24 * hour
        budget().begin(cap)
        pass(3 * minute)
        now += 2 * 24 * hour
        val next = budget()
        assertEquals(3 * minute, next.usedMs(now), "not placed two days back and dropped")
        assertEquals("${now}:${3 * minute}", wall())
    }

    @Test
    fun `a stretch counts up to its process's death when Android recorded it`() {
        val start = now
        exits = listOf(start - hour, start + 2 * minute, start + 5 * minute)
        budget().begin(cap)
        pass(8 * minute)
        // The first death after the start: the system let the lock go then, not at the next start.
        assertEquals(2 * minute, budget().usedMs(now))
        assertEquals("${now - 6 * minute}:${2 * minute}", wall())
    }

    @Test
    fun `a death long after the start still counts at most the cap`() {
        exits = listOf(now + hour)
        budget().begin(cap)
        pass(2 * hour)
        assertEquals(cap, budget().usedMs(now))
    }

    @Test
    fun `without a known death the fallback cap bounds it`() {
        budget().begin(cap, fallbackCapMs = 4 * minute)
        assertEquals(4 * minute, decodePending(store.pending).single().fallbackCapMs)
        pass(9 * minute)
        assertEquals(4 * minute, budget().usedMs(now))
    }

    @Test
    fun `with a known death the full cap applies`() {
        val start = now
        exits = listOf(start + 7 * minute)
        budget().begin(cap, fallbackCapMs = 4 * minute)
        pass(9 * minute)
        assertEquals(7 * minute, budget().usedMs(now))
    }

    @Test
    fun `exit times that can't be read count as unknown`() {
        budget().begin(cap, fallbackCapMs = 4 * minute)
        pass(9 * minute)
        val next = WakeLockBudget(store, bootCount = { boot }, elapsedRealtime = { elapsed }, exitTimes = { error("no access") }) { now }
        assertEquals(4 * minute, next.usedMs(now))
    }
}
