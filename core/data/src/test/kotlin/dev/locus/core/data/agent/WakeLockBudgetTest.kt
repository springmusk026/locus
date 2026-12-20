package dev.locus.core.data.agent

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The rolling 24-hour ledger of wake-lock time (docs/design/stay-awake.md). */
class WakeLockBudgetTest {
    private class MemoryStore : WakeLockLedgerStore {
        var text = ""
        override fun read() = text
        override fun write(value: String) { text = value }
    }

    private val hour = 60 * 60 * 1000L
    private val minute = 60 * 1000L
    private val store = MemoryStore()
    private var now = 100 * hour
    private fun budget() = WakeLockBudget(store) { now }

    @Test
    fun `adds up what was recorded and reports what is left`() {
        val budget = budget()
        budget.record(10 * minute, now)
        budget.record(20 * minute, now)
        assertEquals(30 * minute, budget.usedMs(now))
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS - 30 * minute, budget.remainingMs(now))
        assertEquals(30 * minute, budget.used.value)
    }

    @Test
    fun `the budget is ninety minutes, below the two hours Android vitals counts as excessive`() {
        assertEquals(90 * minute, WakeLockBudget.DAILY_BUDGET_MS)
        assertTrue(WakeLockBudget.DAILY_BUDGET_MS < 2 * hour)
    }

    @Test
    fun `remaining never goes below zero`() {
        val budget = budget()
        budget.record(3 * hour, now)
        assertEquals(0, budget.remainingMs(now))
        assertEquals(0, budget.remainingMs())
    }

    @Test
    fun `time older than 24 hours leaves the total, and a stretch that began before counts only inside the window`() {
        val budget = budget()
        budget.record(30 * minute, now)
        assertEquals(30 * minute, budget.usedMs(now + 23 * hour))
        // The stretch ended exactly 24 h ago: none of it is inside the window.
        assertEquals(0, budget.usedMs(now + 24 * hour))
        // It ended 5 minutes inside the window's start: only those 5 minutes count, though it lasted 30.
        assertEquals(5 * minute, budget.usedMs(now + 24 * hour - 5 * minute))
    }

    @Test
    fun `old entries are dropped from storage at the next record`() {
        val budget = budget()
        budget.record(10 * minute, now)
        now += 25 * hour
        budget.record(5 * minute, now)
        assertEquals("${now}:${5 * minute}", store.text, "only the new entry is kept")
        assertEquals(5 * minute, budget.usedMs(now))
    }

    @Test
    fun `survives a new instance, as after the process died`() {
        budget().record(42 * minute, now)
        now += hour
        val again = budget()
        assertEquals(42 * minute, again.usedMs(now))
        assertEquals(42 * minute, again.used.value)
    }

    @Test
    fun `the ledger stays small`() {
        val budget = budget()
        repeat(3_000) { budget.record(1, now + it * 70_000L) }
        assertEquals(1_000, store.text.split(';').size)
    }

    @Test
    fun `stretches within a minute of each other join, without counting the gap`() {
        val budget = budget()
        budget.record(10 * minute, now)
        // Starts 30 s after the last one ended.
        budget.record(5 * minute, now + 5 * minute + 30_000)
        assertEquals("${now + 5 * minute + 30_000}:${15 * minute}", store.text)
        assertEquals(15 * minute, budget.usedMs(now + 6 * minute))
        // Starts 2 minutes after: its own entry.
        budget.record(minute, now + 8 * minute + 30_000)
        assertEquals(2, store.text.split(';').size)
        assertEquals(16 * minute, budget.usedMs(now + 9 * minute))
    }

    @Test
    fun `a day of re-arms and trigger checks stays far below the cap`() {
        val budget = budget()
        // A run's re-arms every 4 minutes for 3 hours, and ten tasks' 5-second checks every 15 minutes.
        repeat(45) { budget.record(4 * minute, now + it * 4 * minute) }
        repeat(96) { check -> repeat(10) { budget.record(5_000, now + 4 * hour + check * 15 * minute + it * 10_000) } }
        assertTrue(store.text.split(';').size < 1_000)
    }

    @Test
    fun `a clock that was days ahead and is put back doesn't keep the budget spent (#710)`() {
        val budget = budget()
        now += 2 * 24 * hour
        budget.record(90 * minute)
        assertEquals(0, budget.remainingMs())
        // Network time puts the clock back: the stretches it recorded now all lie in the future.
        now -= 2 * 24 * hour
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS, budget.remainingMs())
        budget.refresh()
        assertEquals(0, budget.used.value)
        // The ledger kept in preferences was cleaned too, so the time doesn't come back with a new process.
        assertEquals("", store.text)
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS, budget().remainingMs())
    }

    @Test
    fun `a ledger saved while the clock was ahead is cleaned when it is loaded`() {
        store.text = "${now + 2 * 24 * hour}:${90 * minute}"
        val budget = budget()
        assertEquals(0, budget.used.value)
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS, budget.remainingMs())
        assertEquals("", store.text)
    }

    @Test
    fun `a clock put back a few minutes counts the stretch only up to now, and once`() {
        val budget = budget()
        budget.record(30 * minute)
        now -= 5 * minute
        // The last 5 minutes of the stretch are in the future now: they don't count.
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS - 25 * minute, budget.remainingMs())
        assertEquals("${now}:${25 * minute}", store.text)
        // Time goes on and a new stretch joins the trimmed one, without the old end coming back.
        now += 10 * minute
        budget.record(10 * minute)
        assertEquals(35 * minute, budget.usedMs(now))
        assertEquals(1, store.text.split(';').size)
    }

    @Test
    fun `a new record after the clock went back drops the stretches that lie in the future`() {
        val budget = budget()
        now += 2 * 24 * hour
        budget.record(80 * minute)
        now -= 2 * 24 * hour
        budget.record(10 * minute)
        assertEquals("${now}:${10 * minute}", store.text)
        assertEquals(10 * minute, budget.used.value)
    }

    @Test
    fun `nothing or less is not recorded, and a damaged ledger reads as empty`() {
        val budget = budget()
        budget.record(0, now)
        budget.record(-5, now)
        assertEquals("", store.text)
        store.text = "garbage;1:2:3;x:y;"
        assertEquals(0, WakeLockBudget(store) { now }.usedMs(now))
    }
}
