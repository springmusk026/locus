package dev.locus.core.data.agent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [RunWakeLock] with the day's budget (docs/design/stay-awake.md): clamped to what is left, recorded, and said when spent. */
@OptIn(ExperimentalCoroutinesApi::class)
class RunWakeLockBudgetTest {
    private class FakeLock : WakeLockHandle {
        val timeouts = mutableListOf<Long>()
        var held = false
        override fun acquire(timeoutMs: Long) { timeouts += timeoutMs; held = true }
        override fun release() { held = false }
    }

    private class FakeBudget(var remaining: Long) : WakeTimeAllowance {
        val recorded = mutableListOf<Long>()
        override fun remainingMs() = remaining
        override fun record(durationMs: Long) {
            recorded += durationMs
            remaining -= durationMs
        }
    }

    private fun TestScope.wake(lock: FakeLock, budget: FakeBudget, spent: MutableList<Boolean> = mutableListOf()) =
        RunWakeLock(lock, timeoutMs = 600, refreshMs = 240, budget = budget, elapsedMs = { testScheduler.currentTime }, onBudgetSpent = { spent += it })

    @Test
    fun `the timeout is clamped to what is left`() = runTest {
        val lock = FakeLock()
        val job = launch { wake(lock, FakeBudget(remaining = 400)).holdWhile(MutableStateFlow(true)) }
        runCurrent()
        assertEquals(listOf(400L), lock.timeouts)
        job.cancel()
    }

    @Test
    fun `holds the full timeout while there is plenty left`() = runTest {
        val lock = FakeLock()
        val job = launch { wake(lock, FakeBudget(remaining = 10_000)).holdWhile(MutableStateFlow(true)) }
        advanceTimeBy(500)
        assertEquals(listOf(600L, 600L, 600L), lock.timeouts)
        job.cancel()
    }

    @Test
    fun `records the time actually held at each re-arm and at the end`() = runTest {
        val lock = FakeLock()
        val budget = FakeBudget(remaining = 100_000)
        val job = launch { wake(lock, budget).holdWhile(MutableStateFlow(true)) }
        advanceTimeBy(500) // armed at 0, 240 and 480
        assertEquals(listOf(240L, 240L), budget.recorded)
        job.cancel()
        runCurrent()
        assertEquals(listOf(240L, 240L, 20L), budget.recorded, "the last stretch is recorded when the run is cancelled")
        assertFalse(lock.held)
    }

    @Test
    fun `a stretch that ends because nothing needs the lock is recorded and not armed again`() = runTest {
        val lock = FakeLock()
        val budget = FakeBudget(remaining = 100_000)
        val needed = MutableStateFlow(true)
        val job = launch { wake(lock, budget).holdWhile(needed) }
        runCurrent()
        advanceTimeBy(100)
        needed.value = false
        runCurrent()
        assertEquals(listOf(100L), budget.recorded)
        assertFalse(lock.held)
        job.cancel()
    }

    @Test
    fun `stops arming once the budget is spent, and says so once`() = runTest {
        val lock = FakeLock()
        val spent = mutableListOf<Boolean>()
        val budget = FakeBudget(remaining = 500)
        val job = launch { wake(lock, budget, spent).holdWhile(MutableStateFlow(true)) }
        advanceTimeBy(10_000)
        // Each re-arm (every 240) is clamped to what is left: 500, then 260, then 20; then nothing more.
        assertEquals(listOf(500L, 260L, 20L), lock.timeouts)
        assertEquals(500L, budget.recorded.sum())
        assertFalse(lock.held)
        assertEquals(listOf(true), spent)
        job.cancel()
        runCurrent()
        assertEquals(listOf(true, false), spent, "cleared when the run ends")
    }

    @Test
    fun `a spent budget isn't reported when nothing needs the CPU`() = runTest {
        val lock = FakeLock()
        val spent = mutableListOf<Boolean>()
        val job = launch { wake(lock, FakeBudget(remaining = 0), spent).holdWhile(MutableStateFlow(true), stillNeeded = { false }) }
        advanceTimeBy(1_000)
        assertTrue(lock.timeouts.isEmpty())
        assertTrue(spent.isEmpty())
        job.cancel()
    }

    @Test
    fun `no time left at the start means the lock is never armed`() = runTest {
        val lock = FakeLock()
        val spent = mutableListOf<Boolean>()
        val job = launch { wake(lock, FakeBudget(remaining = 0), spent).holdWhile(MutableStateFlow(true)) }
        advanceTimeBy(1_000)
        assertTrue(lock.timeouts.isEmpty())
        assertEquals(listOf(true), spent)
        job.cancel()
    }
}
