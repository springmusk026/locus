package dev.locus.core.ondevice

import dev.locus.core.llm.StopReason
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How an on-device reply says it ended, so a reply cut short (heat, the light mode cap) never passes as a finished summary. */
class OnDeviceStopTest {
    @Test
    fun `a reply cut short says so, one that calls a tool or ends on its own doesn't`() {
        assertEquals(StopReason.MAX_TOKENS, onDeviceStopReason(hasCalls = false, cutOff = true))
        assertEquals(StopReason.END_TURN, onDeviceStopReason(hasCalls = false, cutOff = false))
        assertEquals(StopReason.TOOL_USE, onDeviceStopReason(hasCalls = true, cutOff = false))
    }

    @Test
    fun `light mode's cap is reached when the reply decoded as many tokens as it allows`() {
        assertTrue(reachedOutputCap(decoded = LIGHT_MAX_OUTPUT_TOKENS, cap = LIGHT_MAX_OUTPUT_TOKENS))
        assertFalse(reachedOutputCap(decoded = LIGHT_MAX_OUTPUT_TOKENS - 1, cap = LIGHT_MAX_OUTPUT_TOKENS))
        // No cap (full mode), or the runtime didn't say how many it decoded.
        assertFalse(reachedOutputCap(decoded = 10_000, cap = null))
        assertFalse(reachedOutputCap(decoded = null, cap = LIGHT_MAX_OUTPUT_TOKENS))
    }
}
