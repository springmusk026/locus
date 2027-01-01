package dev.locus.core.data.agent

import android.app.Application
import android.os.SystemClock
import dev.locus.core.data.tasks.MemoryLedger
import dev.locus.core.model.DeviceState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A scheduled job's time in the day's budget ([counted], docs/design/stay-awake.md). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class CountedJobTest {
    private val off = DeviceState(batteryPercent = 80, screenOn = false)
    private val device = MutableStateFlow(off)
    private val ledger = MemoryLedger()
    private val budget = WakeLockBudget(ledger, device = device) { now() }
    private fun now() = 1_798_000_000_000L + SystemClock.elapsedRealtime()
    private fun usedMinutes() = budget.usedMs(now()) / 60_000
    private fun pass(minutes: Long) = SystemClock.sleep(minutes * 60_000)

    @Test
    fun `on the charger or with the screen on it takes nothing from the day`() = runTest {
        for (state in listOf(off.copy(charging = true), off.copy(screenOn = true))) {
            device.value = state
            budget.counted { pass(8) }
        }
        assertEquals(0, usedMinutes())
        assertEquals("", ledger.pending)
    }

    @Test
    fun `only the parts with the screen off on battery count when that changes meanwhile`() = runTest {
        budget.counted {
            pass(2)
            device.value = off.copy(charging = true)
            runCurrent()
            assertEquals("", ledger.pending, "settled when it was plugged in")
            pass(3)
            device.value = off
            runCurrent()
            assertTrue(ledger.pending.isNotEmpty(), "noted, for a process that dies")
            pass(1)
        }
        assertEquals(3, usedMinutes())
        assertEquals("", ledger.pending)
    }

    @Test
    fun `a job that fails counts up to there, and the failure goes on`() = runTest {
        assertFailsWith<IllegalStateException> {
            budget.counted {
                pass(4)
                error("no")
            }
        }
        assertEquals(4, usedMinutes())
    }
}
