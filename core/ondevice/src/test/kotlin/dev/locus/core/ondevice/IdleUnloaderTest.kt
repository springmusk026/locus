package dev.locus.core.ondevice

import dev.locus.core.model.DeviceState
import dev.locus.core.model.PowerPolicy
import dev.locus.core.model.ThermalLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class IdleUnloaderTest {
    private class Rig(scope: TestScope, idle: Boolean = false, state: DeviceState = DeviceState()) {
        val idle = MutableStateFlow(idle)
        val state = MutableStateFlow(state)
        var unloads = 0
        init {
            IdleUnloader(scope.backgroundScope, this.idle, this.state, now = { scope.testScheduler.currentTime }) {
                unloads++
                this.idle.value = false
                true
            }
            scope.runCurrent()
        }
    }

    @Test fun `an idle model is unloaded after ten minutes, not before`() = runTest {
        val rig = Rig(this, idle = true)
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS - 1)
        runCurrent()
        assertEquals(0, rig.unloads)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `work in between restarts the wait`() = runTest {
        val rig = Rig(this, idle = true)
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS - 1_000)
        rig.idle.value = false
        runCurrent()
        rig.idle.value = true
        runCurrent()
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS - 1_000)
        runCurrent()
        assertEquals(0, rig.unloads)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `battery saver shortens the wait to two minutes`() = runTest {
        val rig = Rig(this, idle = true, state = DeviceState(powerSave = true))
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_SAVING_MS + 1)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `low memory partway through counts from when it went idle`() = runTest {
        val rig = Rig(this, idle = true)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, rig.unloads)
        // Idle for a minute already, past the 20 s low-memory wait: unloaded at once.
        rig.state.value = DeviceState(lowMemory = true)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `heat during the wait unloads at two minutes from idle`() = runTest {
        val rig = Rig(this, idle = true)
        advanceTimeBy(30_000)
        rig.state.value = DeviceState(thermal = ThermalLevel.SEVERE)
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_SAVING_MS - 30_000 - 1)
        runCurrent()
        assertEquals(0, rig.unloads)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `a busy or unloaded model is never unloaded`() = runTest {
        val rig = Rig(this, idle = false)
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS * 3)
        runCurrent()
        assertEquals(0, rig.unloads)
    }

    @Test fun `with no screen visible the wait is a minute`() = runTest {
        val rig = Rig(this, idle = true, state = DeviceState(uiHidden = true))
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS - 1)
        runCurrent()
        assertEquals(0, rig.unloads)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `a screen-off run is never unloaded while it works, and the minute counts from its end`() = runTest {
        val rig = Rig(this, idle = false, state = DeviceState(uiHidden = true))
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS)
        runCurrent()
        assertEquals(0, rig.unloads, "busy the whole time")
        rig.idle.value = true
        runCurrent()
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS - 1)
        runCurrent()
        assertEquals(0, rig.unloads)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `coming back to the app puts the wait back to ten minutes`() = runTest {
        val rig = Rig(this, idle = true, state = DeviceState(uiHidden = true))
        advanceTimeBy(30_000)
        rig.state.value = DeviceState(uiHidden = false)
        runCurrent()
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS - 30_000 - 1)
        runCurrent()
        assertEquals(0, rig.unloads, "not at the hidden minute")
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `a refused unload is tried again while the model stays idle`() = runTest {
        val idle = MutableStateFlow(true)
        var asked = 0
        var busy = true
        IdleUnloader(backgroundScope, idle, MutableStateFlow(DeviceState()), now = { testScheduler.currentTime }, retryMs = 30_000) {
            asked++
            if (busy) false else true.also { idle.value = false }
        }
        runCurrent()
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS + 1)
        runCurrent()
        assertEquals(1, asked, "refused: the lock was busy")
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(2, asked, "asked again, still idle")
        busy = false
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(3, asked)
        assertEquals(false, idle.value, "unloaded")
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS * 2)
        runCurrent()
        assertEquals(3, asked, "nothing more once it's unloaded")
    }

    @Test fun `work after a refusal stops the retries`() = runTest {
        val idle = MutableStateFlow(true)
        var asked = 0
        IdleUnloader(backgroundScope, idle, MutableStateFlow(DeviceState()), now = { testScheduler.currentTime }, retryMs = 30_000) {
            asked++
            false
        }
        runCurrent()
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS + 1)
        runCurrent()
        idle.value = false
        runCurrent()
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS)
        runCurrent()
        assertEquals(1, asked)
    }

    @Test fun `idle two minutes in front, then hidden, unloaded a minute after hiding, not at once`() = runTest {
        val rig = Rig(this, idle = true)
        advanceTimeBy(2 * 60_000L)
        rig.state.value = DeviceState(uiHidden = true)
        runCurrent()
        assertEquals(0, rig.unloads, "not the instant the user glances at another app")
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS - 1)
        runCurrent()
        assertEquals(0, rig.unloads)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `idle nine and a half minutes, then hidden, unloaded at ten minutes from idle`() = runTest {
        val rig = Rig(this, idle = true)
        advanceTimeBy(9 * 60_000L + 30_000L)
        rig.state.value = DeviceState(uiHidden = true)
        runCurrent()
        advanceTimeBy(30_000L - 1)
        runCurrent()
        assertEquals(0, rig.unloads)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, rig.unloads, "at 10 min, before the hidden minute is up")
    }

    @Test fun `hidden and back within the minute, ten minutes from idle`() = runTest {
        val rig = Rig(this, idle = true)
        advanceTimeBy(60_000L)
        rig.state.value = DeviceState(uiHidden = true)
        runCurrent()
        advanceTimeBy(40_000L)
        rig.state.value = DeviceState()
        runCurrent()
        advanceTimeBy(PowerPolicy.IDLE_UNLOAD_MS - 100_000L - 1)
        runCurrent()
        assertEquals(0, rig.unloads)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `other changes while hidden don't restart the minute`() = runTest {
        val rig = Rig(this, idle = true)
        advanceTimeBy(2 * 60_000L)
        rig.state.value = DeviceState(uiHidden = true, batteryPercent = 80)
        runCurrent()
        advanceTimeBy(40_000L)
        rig.state.value = DeviceState(uiHidden = true, batteryPercent = 79)
        runCurrent()
        advanceTimeBy(20_000L - 1)
        runCurrent()
        assertEquals(0, rig.unloads)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, rig.unloads, "60 s after hiding, not 60 s after the battery changed")
    }

    @Test fun `low memory while hidden still unloads twenty seconds from idle`() = runTest {
        val rig = Rig(this, idle = true)
        advanceTimeBy(2 * 60_000L)
        rig.state.value = DeviceState(uiHidden = true, lowMemory = true)
        runCurrent()
        assertEquals(1, rig.unloads, "past 20 s from idle already")
    }

    @Test fun `the stop note says why and what was dropped`() {
        val note = HeatStop.note(droppedCalls = 1)
        assertTrue("critical temperature" in note && "kept" in note && "tool call" in note, note)
    }
}
