package dev.locus.core.ondevice

import dev.locus.core.model.DeviceState
import dev.locus.core.model.PowerPolicy
import dev.locus.core.model.ThermalLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class IdleUnloaderTest {
    private class Rig(scope: TestScope, idle: Boolean = false, state: DeviceState = DeviceState(), inUse: Flow<Boolean>? = null) {
        val idle = MutableStateFlow(idle)
        val state = MutableStateFlow(state)
        /** An agent run holds the model ([RunHolds]), unless [inUse] says otherwise. */
        val running = MutableStateFlow(false)
        var unloads = 0
        init {
            IdleUnloader(scope.backgroundScope, this.idle, this.state, inUse ?: running, now = { scope.testScheduler.currentTime }) {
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

    /** Lets [ms] of virtual time pass and runs what's due. */
    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test fun `a hidden background run with a five-minute tool call keeps its model, unloaded a minute after it ends`() = runTest {
        val rig = Rig(this, idle = false, state = DeviceState(uiHidden = true))
        rig.running.value = true
        pass(10_000)
        // The model answered with a tool call; the call takes five minutes.
        rig.idle.value = true
        pass(5 * 60_000L)
        assertEquals(0, rig.unloads, "not idle while the run waits on its tool")
        // The final answer, then the run ends.
        rig.idle.value = false
        pass(5_000)
        rig.idle.value = true
        pass(1_000)
        rig.running.value = false
        pass(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS - 1)
        assertEquals(0, rig.unloads)
        pass(2)
        assertEquals(1, rig.unloads, "a minute after the run ended")
    }

    @Test fun `a live wait for an approval keeps the model, and parking lets the minute start`() = runTest {
        val rig = Rig(this, idle = true, state = DeviceState(uiHidden = true))
        rig.running.value = true
        runCurrent()
        // The run waits for the user to answer a card for twenty minutes, then parks: its job ends.
        pass(20 * 60_000L)
        assertEquals(0, rig.unloads)
        rig.running.value = false
        pass(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS - 1)
        assertEquals(0, rig.unloads)
        pass(2)
        assertEquals(1, rig.unloads)
    }

    @Test fun `low memory mid-run still unloads twenty seconds after the model went idle`() = runTest {
        val rig = Rig(this, idle = false, state = DeviceState(uiHidden = true))
        rig.running.value = true
        rig.idle.value = true
        pass(10_000)
        rig.state.value = DeviceState(uiHidden = true, lowMemory = true)
        pass(PowerPolicy.IDLE_UNLOAD_LOW_MEMORY_MS - 10_000 - 1)
        assertEquals(0, rig.unloads)
        pass(2)
        assertEquals(1, rig.unloads, "20 s from idle, though the run is still going")
    }

    @Test fun `low memory late in a long tool call unloads at once`() = runTest {
        val rig = Rig(this, idle = true)
        rig.running.value = true
        pass(3 * 60_000L)
        assertEquals(0, rig.unloads)
        rig.state.value = DeviceState(lowMemory = true)
        runCurrent()
        assertEquals(1, rig.unloads)
    }

    @Test fun `a run that ends with a screen visible leaves ten minutes from its end`() = runTest {
        val rig = Rig(this, idle = true)
        rig.running.value = true
        pass(PowerPolicy.IDLE_UNLOAD_MS + 4 * 60_000L)
        assertEquals(0, rig.unloads, "fourteen minutes into a tool call")
        rig.running.value = false
        pass(PowerPolicy.IDLE_UNLOAD_MS - 1)
        assertEquals(0, rig.unloads)
        pass(2)
        assertEquals(1, rig.unloads)
    }

    @Test fun `with two runs using the model only the last one's end counts`() = runTest {
        val holds = RunHolds()
        val first = Job()
        val second = Job()
        val rig = Rig(this, idle = true, state = DeviceState(uiHidden = true), inUse = holds.holding(flowOf("gemma")))
        holds.hold(first, "gemma")
        holds.hold(second, "gemma")
        pass(2 * 60_000L)
        first.complete()
        pass(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS * 3)
        assertEquals(0, rig.unloads, "the second run still uses it")
        second.complete()
        pass(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS - 1)
        assertEquals(0, rig.unloads)
        pass(2)
        assertEquals(1, rig.unloads)
    }

    @Test fun `a run that used another model doesn't keep this one`() = runTest {
        val holds = RunHolds()
        val rig = Rig(this, idle = true, state = DeviceState(uiHidden = true), inUse = holds.holding(flowOf("gemma")))
        holds.hold(Job(), "qwen")
        pass(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS + 1)
        assertEquals(1, rig.unloads)
    }

    @Test fun `the stop note says why and what was dropped`() {
        val note = HeatStop.note(droppedCalls = 1)
        assertTrue("critical temperature" in note && "kept" in note && "tool call" in note, note)
    }
}
