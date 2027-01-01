package dev.locus.core.data.agent

import dev.locus.core.data.tasks.MemoryLedger
import dev.locus.core.model.AwakeTime
import dev.locus.core.model.DeviceState
import dev.locus.core.model.ThermalLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How long [RunWakeLock] holds under the phone's state and what the user allowed (#1055, docs/design/stay-awake.md), with
 * the real limits and a real ledger.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RunWakeLockTermsTest {
    /** A lock that ends by itself when its timeout is up, as Android's does: only re-arming keeps it held. */
    private class FakeLock(private val now: () -> Long) : WakeLockHandle {
        private var until = 0L
        var releases = 0

        /** Times it was found run out when it was armed again: the CPU could have slept there. */
        var gaps = 0
        private var taken = false
        val held get() = taken && now() < until
        override fun acquire(timeoutMs: Long) {
            if (taken && !held) gaps++
            taken = true
            until = now() + timeoutMs
        }
        override fun release() {
            if (taken) releases++
            taken = false
        }
    }

    private val off = DeviceState(batteryPercent = 80, screenOn = false)

    private inner class Fixture(private val test: TestScope, state: DeviceState, allowed: Boolean = false) {
        val lock = FakeLock { now }
        val needed = MutableStateFlow(true)
        val notices = WakeNotices()

        /** Whether the lock was still held each time a reason was said. */
        val heldWhenSaid = mutableListOf<Boolean>()
        val rooms = mutableListOf<Boolean>()
        val store = MemoryLedger()
        val budget = budget()
        val terms = MutableStateFlow(WakeTerms(state, allowed))
        val said = mutableListOf<WakeStop?>()
        val stop get() = said.lastOrNull()
        private val job: Job = test.backgroundScope.launch {
            val room = { usual: Boolean ->
                rooms += usual
                notices.offerAgain(usual)
            }
            val stopped = { why: WakeStop? ->
                said += why
                if (why != null) heldWhenSaid += lock.held
            }
            RunWakeLock(lock, budget = budget, elapsedMs = { now }, terms = terms, onBudgetRoom = room, onStop = stopped).holdWhile(needed)
        }

        private val now get() = test.testScheduler.currentTime

        /** A new process on the same ledger. */
        fun budget() = WakeLockBudget(store, bootCount = { 1 }, elapsedRealtime = { now }) { START + now }

        fun pass(time: Duration) {
            test.advanceTimeBy(time)
            test.runCurrent()
        }

        fun set(state: DeviceState, allowed: Boolean = false) {
            terms.value = WakeTerms(state, allowed)
            test.runCurrent()
        }

        fun usedMinutes() = budget.usedMs(START + now) / 60_000
        suspend fun end() {
            job.cancel()
            job.join()
        }

        init {
            test.runCurrent()
        }
    }

    @Test
    fun `by default a run stands still after an hour less a minute, and says so while it still can`() = runTest {
        val f = Fixture(this, off)
        f.pass(58.minutes + 50.seconds)
        assertTrue(f.lock.held)
        f.pass(10.seconds)
        assertFalse(f.lock.held)
        assertEquals(listOf<WakeStop?>(WakeStop.LIMIT), f.said)
        assertEquals(listOf(true), f.heldWhenSaid, "said before the CPU may sleep")
        assertEquals(58, f.usedMinutes())
        assertEquals(0, f.lock.gaps)
        f.pass(5.hours)
        assertFalse(f.lock.held, "nobody came back, so it stays that way")
        assertEquals(listOf<WakeStop?>(WakeStop.LIMIT), f.said, "said once")
    }

    @Test
    fun `it stays said while the screen is on, and a stretch starts again when it goes off`() = runTest {
        val f = Fixture(this, off)
        f.pass(1.hours)
        f.set(off.copy(screenOn = true))
        assertTrue(f.lock.held, "ready for when the screen goes off")
        assertEquals(WakeStop.LIMIT, f.stop, "this is when someone reads it")
        f.set(off)
        assertTrue(f.lock.held, "the day has half an hour left")
        assertNull(f.stop)
        f.pass(1.hours)
        assertFalse(f.lock.held)
        assertEquals(WakeStop.LIMIT, f.stop)
        assertEquals(listOf(true, true), f.heldWhenSaid, "the day's end is said in time too")
        assertEquals(89, f.usedMinutes(), "90, less the seconds to say it")
    }

    @Test
    fun `time with the screen on isn't taken from the day`() = runTest {
        val f = Fixture(this, off.copy(screenOn = true))
        f.pass(5.hours)
        assertTrue(f.lock.held)
        assertEquals(0, f.usedMinutes())
        assertEquals("", f.store.pending, "nor noted for a process that dies")
        f.set(off)
        f.pass(20.minutes)
        assertEquals(20, f.budget().usedMs(START + testScheduler.currentTime) / 60_000, "from when it went off, in the next process too")
        assertEquals(0, f.lock.gaps)
        assertEquals(0, f.lock.releases, "never let go in between, or the CPU could sleep right there")
    }

    @Test
    fun `plugged in there is no daily limit, only one for a run that never ends`() = runTest {
        val f = Fixture(this, off)
        f.pass(1.hours)
        val used = f.usedMinutes()
        f.set(off.copy(charging = true))
        assertTrue(f.lock.held)
        assertNull(f.stop)
        f.pass(11.hours)
        assertTrue(f.lock.held, "through the night")
        assertEquals(0, f.lock.gaps, "never run out in between")
        f.pass(2.hours)
        assertFalse(f.lock.held)
        assertEquals(WakeStop.LONG_LIMIT, f.stop)
        assertEquals(used, f.usedMinutes(), "the charger's time isn't taken from the day")
    }

    @Test
    fun `unplugged, the day's limit counts again at once`() = runTest {
        val f = Fixture(this, off.copy(charging = true))
        val before = f.rooms.size
        f.pass(3.hours)
        f.budget.record(WakeLockBudget.DAILY_BUDGET_MS)
        assertFalse(f.rooms.size > before, "the charger isn't time left in the day")
        f.set(off)
        assertFalse(f.lock.held)
        assertEquals(WakeStop.LIMIT, f.stop)
    }

    @Test
    fun `allowed longer it goes on to six hours of the day, the usual limit included`() = runTest {
        val f = Fixture(this, off)
        f.pass(1.hours)
        f.set(off, allowed = true)
        assertTrue(f.lock.held, "at once, not at the next check")
        assertNull(f.stop)
        f.pass(4.hours)
        assertTrue(f.lock.held)
        f.pass(2.hours)
        assertFalse(f.lock.held)
        assertEquals(WakeStop.LONG_LIMIT, f.stop)
        assertEquals(359, f.usedMinutes(), "6 hours, less the seconds to say it")
        assertEquals(0, f.lock.gaps)
    }

    @Test
    fun `allowed longer, a process that dies doesn't forget what was used`() = runTest {
        val f = Fixture(this, off, allowed = true)
        f.pass(5.hours)
        // No end is recorded: the next process reads the ledger and the arm left pending.
        val next = f.budget()
        assertEquals(0, next.remainingMs())
        assertTrue(next.remainingMs(longer = true) <= 1.hours.inWholeMilliseconds)
        assertTrue(next.remainingMs(longer = true) >= 55.minutes.inWholeMilliseconds)
    }

    @Test
    fun `allowed longer, a hot phone or a low battery stops it past the usual limit and says why`() = runTest {
        listOf(off.copy(thermal = ThermalLevel.SEVERE), off.copy(batteryPercent = 15), off.copy(powerSave = true)).forEach { state ->
            val f = Fixture(this, off, allowed = true)
            f.pass(2.hours)
            assertTrue(f.lock.held)
            f.set(state, allowed = true)
            assertFalse(f.lock.held, "$state")
            assertEquals(WakeStop.PHONE, f.stop)
            f.set(off, allowed = true)
            assertTrue(f.lock.held, "and goes on once the phone can spare it")
            assertNull(f.stop)
            f.end()
        }
    }

    @Test
    fun `within the usual limit heat and a low battery change nothing`() = runTest {
        val f = Fixture(this, off.copy(thermal = ThermalLevel.SEVERE, batteryPercent = 5, powerSave = true))
        f.pass(40.minutes)
        assertTrue(f.lock.held)
        assertNull(f.stop)
    }

    @Test
    fun `hot on the charger the usual limit applies, but nothing is taken from the day`() = runTest {
        val f = Fixture(this, off.copy(charging = true, thermal = ThermalLevel.SEVERE), allowed = true)
        f.pass(50.minutes)
        assertTrue(f.lock.held)
        f.pass(10.minutes)
        assertFalse(f.lock.held)
        assertEquals(WakeStop.PHONE, f.stop)
        assertEquals(0, f.usedMinutes())
    }

    @Test
    fun `the longer limit's end is said again on a day that had time again`() = runTest {
        val f = Fixture(this, off, allowed = true)
        f.pass(7.hours)
        assertEquals(WakeStop.LONG_LIMIT, f.stop)
        assertEquals(true, f.notices.tell(WakeStop.LONG_LIMIT))
        f.notices.close("a", WakeStop.LONG_LIMIT)
        // The run ends; the next one is a day later, with the setting still on.
        f.needed.value = false
        f.pass(26.hours)
        f.needed.value = true
        f.pass(7.hours)
        assertEquals(WakeStop.LONG_LIMIT, f.stop)
        assertFalse(f.notices.isClosed("a", WakeStop.LONG_LIMIT))
        assertEquals(true, f.notices.tell(WakeStop.LONG_LIMIT))
        assertTrue(true in f.rooms, "the usual limit had time again as well")
    }

    @Test
    fun `time for the longer limit only isn't time for the usual one`() = runTest {
        val f = Fixture(this, off, allowed = true)
        f.budget.record(2.hours.inWholeMilliseconds)
        f.rooms.clear()
        f.pass(10.minutes)
        assertEquals(setOf(false), f.rooms.toSet())
    }

    @Test
    fun `Keep going is offered only where it gives more`() = runTest {
        val stops = listOf(off, off.copy(thermal = ThermalLevel.SEVERE), off.copy(batteryPercent = 20), off.copy(powerSave = true)).map { state ->
            val f = Fixture(this, state)
            f.pass(1.hours)
            f.stop.also { f.end() }
        }
        assertEquals(listOf<WakeStop?>(WakeStop.LIMIT, WakeStop.PHONE, WakeStop.PHONE, WakeStop.PHONE), stops)
        // Six hours used already, then turned off in Settings: nothing more to allow.
        val f = Fixture(this, off.copy(screenOn = true))
        f.budget.record(WakeLockBudget.LONG_BUDGET_MS)
        f.set(off)
        assertEquals(WakeStop.LONG_LIMIT, f.stop)
    }

    @Test
    fun `what the lock goes by`() {
        assertEquals(WakeTerms(AwakeTime.DAILY, canAllow = true, screenOn = true, counts = false), WakeTerms(DeviceState(), allowed = false))
        assertEquals(WakeTerms(AwakeTime.LONG, canAllow = false, screenOn = false, counts = true), WakeTerms(off, allowed = true))
        assertEquals(WakeTerms(AwakeTime.DAILY, canAllow = false, counts = false), WakeTerms(off.copy(charging = true, thermal = ThermalLevel.SEVERE), allowed = false))
    }

    private companion object {
        const val START = 1_798_000_000_000L
    }
}
