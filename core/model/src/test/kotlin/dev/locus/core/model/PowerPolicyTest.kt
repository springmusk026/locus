package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PowerPolicyTest {
    private val on = PowerSettings()
    private val hot = DeviceState(thermal = ThermalLevel.SEVERE)
    private val critical = DeviceState(thermal = ThermalLevel.CRITICAL)
    private val saver = DeviceState(powerSave = true)

    @Test fun `thermal levels map Android's numbers, unknown high values count as the highest`() {
        assertEquals(ThermalLevel.NONE, ThermalLevel.fromAndroid(0))
        assertEquals(ThermalLevel.SEVERE, ThermalLevel.fromAndroid(3))
        assertEquals(ThermalLevel.SHUTDOWN, ThermalLevel.fromAndroid(6))
        assertEquals(ThermalLevel.SHUTDOWN, ThermalLevel.fromAndroid(42))
        assertEquals(ThermalLevel.NONE, ThermalLevel.fromAndroid(-1))
    }

    @Test fun `background work waits from severe up and in battery saver, heat first`() {
        assertNull(PowerPolicy.deferReason(DeviceState(thermal = ThermalLevel.MODERATE), on))
        assertEquals(PauseReason.HOT, PowerPolicy.deferReason(hot, on))
        assertEquals(PauseReason.HOT, PowerPolicy.deferReason(critical.copy(powerSave = true), on))
        assertEquals(PauseReason.POWER_SAVE, PowerPolicy.deferReason(saver, on))
        assertNull(PowerPolicy.deferReason(DeviceState(batteryPercent = 5), on), "a low battery alone is WorkManager's job")
    }

    @Test fun `work held for heat cools down while the phone is still warm`() {
        assertTrue(PowerPolicy.coolingDown(DeviceState(thermal = ThermalLevel.MODERATE), on))
        assertTrue(PowerPolicy.coolingDown(hot, on))
        assertFalse(PowerPolicy.coolingDown(DeviceState(thermal = ThermalLevel.LIGHT), on))
        assertFalse(PowerPolicy.coolingDown(DeviceState(thermal = ThermalLevel.MODERATE), on.copy(deferWhenHot = false)))
    }

    @Test fun `turning deferral off runs everything`() {
        assertNull(PowerPolicy.deferReason(critical, on.copy(deferWhenHot = false)))
    }

    @Test fun `on-device warning at severe, critical or battery saver`() {
        assertNull(PowerPolicy.localWarning(DeviceState(), on))
        assertNull(PowerPolicy.localWarning(DeviceState(thermal = ThermalLevel.MODERATE), on))
        assertEquals(PauseReason.HOT, PowerPolicy.localWarning(hot, on)?.reason)
        assertEquals(ThermalLevel.CRITICAL, PowerPolicy.localWarning(critical, on)?.thermal)
        assertEquals(PauseReason.POWER_SAVE, PowerPolicy.localWarning(saver, on)?.reason)
        assertNull(PowerPolicy.localWarning(hot, on.copy(warnOnDevice = false)))
    }

    @Test fun `a headroom forecast of severe throttling warns before the status changes`() {
        val w = PowerPolicy.localWarning(DeviceState(thermal = ThermalLevel.LIGHT), on, headroom = 1.05f)
        assertEquals(PauseReason.HOT, w?.reason)
        assertEquals(ThermalLevel.SEVERE, w?.thermal)
        assertNull(PowerPolicy.localWarning(DeviceState(), on, headroom = 0.8f))
        assertNull(PowerPolicy.localWarning(DeviceState(), on, headroom = Float.NaN))
    }

    @Test fun `fewer threads only matter on a CPU engine`() {
        assertTrue(PowerPolicy.localWarning(hot, on, onGpu = false)!!.fewerThreads)
        assertFalse(PowerPolicy.localWarning(hot, on, onGpu = true)!!.fewerThreads)
        assertFalse(PowerPolicy.localWarning(hot, on, onGpu = null)!!.fewerThreads)
    }

    @Test fun `generation stops at critical and above only`() {
        assertFalse(PowerPolicy.stopLocalGeneration(hot))
        assertTrue(PowerPolicy.stopLocalGeneration(critical))
        assertTrue(PowerPolicy.stopLocalGeneration(DeviceState(thermal = ThermalLevel.EMERGENCY)))
        assertFalse(PowerPolicy.stopLocalGeneration(saver))
    }

    @Test fun `idle unload is sooner in battery saver, heat and low memory`() {
        assertEquals(PowerPolicy.IDLE_UNLOAD_MS, PowerPolicy.idleUnloadMs(DeviceState()))
        assertEquals(PowerPolicy.IDLE_UNLOAD_SAVING_MS, PowerPolicy.idleUnloadMs(saver))
        assertEquals(PowerPolicy.IDLE_UNLOAD_SAVING_MS, PowerPolicy.idleUnloadMs(hot))
        assertEquals(PowerPolicy.IDLE_UNLOAD_LOW_MEMORY_MS, PowerPolicy.idleUnloadMs(saver.copy(lowMemory = true)))
        assertTrue(PowerPolicy.IDLE_UNLOAD_LOW_MEMORY_MS < PowerPolicy.IDLE_UNLOAD_SAVING_MS)
    }

    @Test fun `with no screen visible an idle model is unloaded after a minute, low memory still first`() {
        val hidden = DeviceState(uiHidden = true)
        assertEquals(60_000L, PowerPolicy.IDLE_UNLOAD_HIDDEN_MS)
        assertEquals(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS, PowerPolicy.idleUnloadMs(hidden))
        assertEquals(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS, PowerPolicy.idleUnloadMs(saver.copy(uiHidden = true)))
        assertEquals(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS, PowerPolicy.idleUnloadMs(hot.copy(uiHidden = true)))
        assertEquals(PowerPolicy.IDLE_UNLOAD_LOW_MEMORY_MS, PowerPolicy.idleUnloadMs(hidden.copy(lowMemory = true)))
        assertTrue(PowerPolicy.IDLE_UNLOAD_LOW_MEMORY_MS < PowerPolicy.IDLE_UNLOAD_HIDDEN_MS)
        assertTrue(PowerPolicy.IDLE_UNLOAD_HIDDEN_MS < PowerPolicy.IDLE_UNLOAD_SAVING_MS)
        // Settings' line doesn't mention it.
        assertEquals(PowerPolicy.describe(DeviceState()), PowerPolicy.describe(hidden))
    }

    @Test fun `the hidden minute counts from the later of idle and hidden, capped by the visible wait`() {
        val hidden = DeviceState(uiHidden = true)
        val min = 60_000L
        assertEquals(3 * min, PowerPolicy.idleUnloadAt(hidden, idleSince = 0, hiddenSince = 2 * min))
        assertEquals(10 * min, PowerPolicy.idleUnloadAt(hidden, idleSince = 0, hiddenSince = 9 * min + 30_000))
        assertEquals(5 * min + 60_000, PowerPolicy.idleUnloadAt(hidden, idleSince = 5 * min, hiddenSince = 0), "hidden first: a minute from idle")
        assertEquals(2 * min, PowerPolicy.idleUnloadAt(saver.copy(uiHidden = true), idleSince = 0, hiddenSince = 90_000), "saver's two minutes cap it")
        assertEquals(20_000L, PowerPolicy.idleUnloadAt(hidden.copy(lowMemory = true), idleSince = 0, hiddenSince = 2 * min))
        assertEquals(10 * min, PowerPolicy.idleUnloadAt(DeviceState(), idleSince = 0, hiddenSince = null))
    }

    @Test fun `a model a run still uses has no unload time unless memory is short, and the wait starts at the run's end`() {
        val hidden = DeviceState(uiHidden = true)
        val min = 60_000L
        assertNull(PowerPolicy.idleUnloadAt(hidden, idleSince = 0, hiddenSince = 0, inUse = true, usedUntil = null))
        assertNull(PowerPolicy.idleUnloadAt(saver, idleSince = 0, hiddenSince = null, inUse = true, usedUntil = null))
        assertEquals(20_000L, PowerPolicy.idleUnloadAt(hidden.copy(lowMemory = true), idleSince = 0, hiddenSince = 0, inUse = true, usedUntil = null))
        // Hidden all along, the run ends at 5 min: a minute from then.
        assertEquals(6 * min, PowerPolicy.idleUnloadAt(hidden, idleSince = 0, hiddenSince = 0, inUse = false, usedUntil = 5 * min))
        // Visible: ten minutes from the run's end.
        assertEquals(15 * min, PowerPolicy.idleUnloadAt(DeviceState(), idleSince = 0, hiddenSince = null, inUse = false, usedUntil = 5 * min))
        // A run that ended before the model last went idle (a title asked after it) changes nothing.
        assertEquals(PowerPolicy.idleUnloadAt(hidden, 3 * min, 0), PowerPolicy.idleUnloadAt(hidden, idleSince = 3 * min, hiddenSince = 0, inUse = false, usedUntil = min))
        assertEquals(PowerPolicy.idleUnloadAt(hidden, 0, 2 * min), PowerPolicy.idleUnloadAt(hidden, idleSince = 0, hiddenSince = 2 * min, inUse = false, usedUntil = null))
    }

    @Test fun `a run keeps to the day's usual limit unless the user allowed more, or the phone is plugged in`() {
        val onBattery = DeviceState(batteryPercent = 64)
        assertEquals(AwakeTime.DAILY, PowerPolicy.awakeTime(onBattery, allowed = PowerSettings().longRuns), "off by default")
        assertEquals(AwakeTime.LONG, PowerPolicy.awakeTime(onBattery, allowed = true))
        assertEquals(AwakeTime.CHARGING, PowerPolicy.awakeTime(onBattery.copy(charging = true), allowed = false))
        assertEquals(AwakeTime.LONG, PowerPolicy.awakeTime(DeviceState(), allowed = true), "a level that isn't known doesn't count as low")
    }

    @Test fun `more than the usual limit is never for a hot phone, nor on battery for a low one or in battery saver`() {
        val fine = DeviceState(batteryPercent = 64)
        listOf(
            fine.copy(thermal = ThermalLevel.SEVERE), fine.copy(thermal = ThermalLevel.SEVERE, charging = true),
            fine.copy(powerSave = true), fine.copy(batteryPercent = PowerPolicy.LOW_BATTERY_PERCENT),
        ).forEach { assertEquals(AwakeTime.DAILY, PowerPolicy.awakeTime(it, allowed = true), "$it") }
        assertEquals(AwakeTime.LONG, PowerPolicy.awakeTime(fine.copy(batteryPercent = PowerPolicy.LOW_BATTERY_PERCENT + 1, thermal = ThermalLevel.MODERATE), allowed = true))
        // On the charger a low battery is filling up again.
        assertEquals(AwakeTime.CHARGING, PowerPolicy.awakeTime(fine.copy(batteryPercent = 5, powerSave = true, charging = true), allowed = false))
    }

    @Test fun `only the screen off on battery uses the day's time, whatever the heat`() {
        val off = DeviceState(screenOn = false)
        assertTrue(off.usesScreenOffTime)
        assertFalse(off.copy(charging = true, thermal = ThermalLevel.SEVERE).usesScreenOffTime)
        assertFalse(DeviceState().usesScreenOffTime)
    }

    @Test fun `services are suggested for stopping only at critical with some running`() {
        assertFalse(PowerPolicy.suggestStoppingServices(hot, 2))
        assertFalse(PowerPolicy.suggestStoppingServices(critical, 0))
        assertTrue(PowerPolicy.suggestStoppingServices(critical, 1))
    }

    @Test fun `task defaults are battery not low, and older tasks keep no conditions`() {
        assertEquals(TaskConditions(requiresCharging = false, unmeteredOnly = false, batteryNotLow = true), PowerSettings().taskDefaults)
        assertTrue(PowerSettings().downloadsUnmeteredOnly)
        assertEquals("Only while the battery isn't low", TaskConditions().summary)
        assertEquals("Any time", TaskConditions.LEGACY.summary)
        assertEquals("Only when charging, on Wi-Fi", TaskConditions(requiresCharging = true, unmeteredOnly = true).summary)
    }

    @Test fun `the description reads as one line`() {
        assertEquals(
            "Hot · 41%, charging · battery saver · metered network",
            PowerPolicy.describe(DeviceState(ThermalLevel.SEVERE, 41, charging = true, powerSave = true, network = NetworkKind.METERED)),
        )
    }
}
