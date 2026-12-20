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
        assertEquals(1, store.text.split(';').size)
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
        repeat(2_000) { budget.record(1, now + it) }
        assertTrue(store.text.split(';').size <= 600)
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
