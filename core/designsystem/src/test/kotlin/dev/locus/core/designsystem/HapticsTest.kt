package dev.locus.core.designsystem

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import org.junit.Test
import kotlin.test.assertEquals

/** Each haptic meaning plays Android's standard constant for it, and nothing else (docs/design/design-system.md, "Haptics"). */
class HapticsTest {
    @Test
    fun `each meaning maps to its standard feedback constant`() {
        assertEquals(HapticFeedbackType.Confirm, hapticType(Haptic.Confirm))
        assertEquals(HapticFeedbackType.Reject, hapticType(Haptic.Reject))
        assertEquals(HapticFeedbackType.ToggleOn, hapticType(Haptic.ToggleOn))
        assertEquals(HapticFeedbackType.ToggleOff, hapticType(Haptic.ToggleOff))
        assertEquals(HapticFeedbackType.SegmentTick, hapticType(Haptic.Tick))
    }

    @Test
    fun `the helper plays one constant per call`() {
        val played = mutableListOf<HapticFeedbackType>()
        val haptics = LocusHaptics(object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                played += hapticFeedbackType
            }
        })
        haptics.confirm()
        haptics.reject()
        haptics.toggle(on = true)
        haptics.toggle(on = false)
        haptics.tick()
        assertEquals(
            listOf(HapticFeedbackType.Confirm, HapticFeedbackType.Reject, HapticFeedbackType.ToggleOn, HapticFeedbackType.ToggleOff, HapticFeedbackType.SegmentTick),
            played,
        )
    }
}
