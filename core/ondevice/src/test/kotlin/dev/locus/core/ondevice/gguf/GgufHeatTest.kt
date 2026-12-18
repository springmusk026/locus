package dev.locus.core.ondevice.gguf

import dev.locus.core.model.DeviceState
import dev.locus.core.model.ThermalLevel
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #585: the critical-heat stop of a llama.cpp reply, at its start and after it finished. */
class GgufHeatTest {
    @Test
    fun `a reply isn't started when the phone is already at critical heat`() {
        val refusal = assertNotNull(GgufHeat.refusal(DeviceState(thermal = ThermalLevel.CRITICAL)))
        assertTrue("too hot" in refusal.message.orEmpty())
        assertFalse(refusal.retryable, "retrying at once would run hot again")
        assertNull(GgufHeat.refusal(DeviceState(thermal = ThermalLevel.SEVERE)))
        assertNull(GgufHeat.refusal(DeviceState()))
    }

    @Test
    fun `heat that rose after the reply finished doesn't cut it off`() {
        assertFalse(GgufHeat.stoppedHot(heatFlagged = true, nativeStop = "eos"))
        assertFalse(GgufHeat.stoppedHot(heatFlagged = true, nativeStop = "length"))
        assertTrue(GgufHeat.stoppedHot(heatFlagged = true, nativeStop = "cancelled"))
        // The user's Stop alone isn't heat.
        assertFalse(GgufHeat.stoppedHot(heatFlagged = false, nativeStop = "cancelled"))
    }
}
