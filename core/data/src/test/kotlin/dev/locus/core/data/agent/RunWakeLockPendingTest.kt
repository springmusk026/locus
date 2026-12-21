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
import kotlin.test.assertNotEquals

/** Each arm of [RunWakeLock] is noted as pending in the budget, so a killed process still counts it (#717). */
@OptIn(ExperimentalCoroutinesApi::class)
class RunWakeLockPendingTest {
    private class FakeLock : WakeLockHandle {
        val timeouts = mutableListOf<Long>()
        override fun acquire(timeoutMs: Long) { timeouts += timeoutMs }
        override fun release() = Unit
    }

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

    private val start = 1_000 * 60 * 60 * 1000L
    private val store = MemoryStore()

    private fun TestScope.budget() =
        WakeLockBudget(store, bootCount = { 3 }, elapsedRealtime = { testScheduler.currentTime }) { start + testScheduler.currentTime }

    /** The ledger as `end:duration` parts, without the elapsed-clock anchors (#746). */
    private fun wall() = store.text.split(';').joinToString(";") { it.split(':').take(2).joinToString(":") }

    private fun TestScope.wake(budget: WakeLockBudget, lock: FakeLock = FakeLock()) =
        RunWakeLock(lock, timeoutMs = 600, refreshMs = 240, budget = budget, minArmMs = 1, elapsedMs = { testScheduler.currentTime })

    @Test
    fun `an arm is pending with its timeout as the cap, a re-arm replaces it and the end clears it`() = runTest {
        val job = launch { wake(budget()).holdWhile(MutableStateFlow(true)) }
        runCurrent()
        val first = decodePending(store.pending).single()
        assertEquals(600, first.capMs)
        assertEquals(start, first.startWall)
        assertEquals(3, first.bootCount)
        advanceTimeBy(241)
        val second = decodePending(store.pending).single()
        assertNotEquals(first.id, second.id)
        assertEquals(600, second.capMs)
        assertEquals("${start + 240}:240", wall(), "the first arm recorded at the re-arm")
        job.cancel()
        runCurrent()
        assertEquals("", store.pending)
        assertEquals("${start + 241}:241", wall())
    }

    @Test
    fun `a clamped arm is pending with the clamped timeout`() = runTest {
        budget().record(WakeLockBudget.DAILY_BUDGET_MS - 400, start)
        val lock = FakeLock()
        val job = launch { wake(budget(), lock).holdWhile(MutableStateFlow(true)) }
        runCurrent()
        assertEquals(listOf(400L), lock.timeouts)
        assertEquals(400, decodePending(store.pending).single().capMs)
        job.cancel()
    }

    @Test
    fun `an arm of a killed process counts at the next start, up to its timeout`() = runTest {
        val job = launch { wake(budget()).holdWhile(MutableStateFlow(true)) }
        runCurrent()
        // The process dies here: the run lock never re-arms or ends. 200 ms later the next one starts.
        val snapshot = store.pending
        advanceTimeBy(200)
        val killedStore = MemoryStore().apply { pending = snapshot }
        val next = WakeLockBudget(killedStore, bootCount = { 3 }, elapsedRealtime = { 200 }) { start + 200 }
        assertEquals(200, next.usedMs(start + 200))
        val late = WakeLockBudget(MemoryStore().apply { pending = snapshot }, bootCount = { 3 }, elapsedRealtime = { 5_000 }) { start + 5_000 }
        // Its death is unknown here: at most the refresh and SETTLE_SLACK_MS, and never past the timeout.
        assertEquals(600, late.usedMs(start + 5_000), "never past the timeout")
        job.cancel()
    }

    @Test
    fun `a killed arm with no known death counts at most the refresh and the slack, with one the time to it`() = runTest {
        val minute = 60_000L
        val job = launch { RunWakeLock(FakeLock(), budget = budget(), elapsedMs = { testScheduler.currentTime }).holdWhile(MutableStateFlow(true)) }
        runCurrent()
        val note = decodePending(store.pending).single()
        assertEquals(RunWakeLock.TIMEOUT_MS, note.capMs)
        assertEquals(RunWakeLock.REFRESH_MS + RunWakeLock.SETTLE_SLACK_MS, note.fallbackCapMs)
        job.cancel()
        val snapshot = encodePending(listOf(note))
        fun after(ms: Long, exits: List<Long>) = WakeLockBudget(
            MemoryStore().apply { pending = snapshot }, bootCount = { 3 }, elapsedRealtime = { ms }, exitTimes = { exits },
        ) { start + ms }.usedMs(start + ms)
        // A live process would have re-armed after 4 minutes, so with no death known 9 minutes later it counts 4.5.
        assertEquals(RunWakeLock.REFRESH_MS + RunWakeLock.SETTLE_SLACK_MS, after(9 * minute, emptyList()))
        // Android recorded the death 2 minutes in: the system let the lock go then.
        assertEquals(2 * minute, after(9 * minute, listOf(start + 2 * minute)))
        assertEquals(9 * minute, after(9 * minute, listOf(start + 9 * minute)), "a known death, up to the timeout")
    }

    @Test
    fun `an arm whose acquire fails leaves no note`() = runTest {
        val failing = object : WakeLockHandle {
            override fun acquire(timeoutMs: Long) = error("no wake lock")
            override fun release() = Unit
        }
        val budget = budget()
        val job = launch {
            runCatching { RunWakeLock(failing, budget = budget, elapsedMs = { testScheduler.currentTime }).holdWhile(MutableStateFlow(true)) }
        }
        runCurrent()
        assertEquals("", store.pending, "the note of the lock that wasn't taken is dropped")
        assertEquals(0, budget.usedMs(start))
        job.cancel()
    }
}
