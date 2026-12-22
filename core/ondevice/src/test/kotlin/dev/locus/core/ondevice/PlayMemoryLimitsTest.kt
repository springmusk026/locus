package dev.locus.core.ondevice

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Play's anonymous-memory limits by `totalMem` tier (#658): lower bound inclusive, upper exclusive, 1 GB = 1024 MB. */
class PlayMemoryLimitsTest {
    private val mib = 1024L * 1024
    private fun mb(value: Long) = value * mib
    private fun gb(value: Double) = (value * 1024 * mib).toLong()
    private fun limits(fg: Double, bg: Double) = PlayMemoryLimits.Limits(gb(fg), gb(bg))

    @Test fun `no limit below 3200 MB, from 18432 MB, or when the memory is unknown`() {
        assertNull(PlayMemoryLimits.forTotal(0))
        assertNull(PlayMemoryLimits.forTotal(-1))
        assertNull(PlayMemoryLimits.forTotal(mb(3_199)))
        assertNull(PlayMemoryLimits.forTotal(mb(3_200) - 1))
        assertNull(PlayMemoryLimits.forTotal(mb(18_432)))
        assertNull(PlayMemoryLimits.forTotal(mb(24_576)))
    }

    @Test fun `each tier starts at its lower bound and ends just below the next`() {
        assertEquals(limits(2.00, 1.00), PlayMemoryLimits.forTotal(mb(3_200)))
        assertEquals(limits(2.00, 1.00), PlayMemoryLimits.forTotal(mb(4_799)))
        assertEquals(limits(2.25, 1.25), PlayMemoryLimits.forTotal(mb(4_800)))
        assertEquals(limits(2.25, 1.25), PlayMemoryLimits.forTotal(mb(6_799)))
        assertEquals(limits(2.25, 1.50), PlayMemoryLimits.forTotal(mb(6_800)))
        assertEquals(limits(2.25, 1.50), PlayMemoryLimits.forTotal(mb(9_215)))
        assertEquals(limits(3.25, 1.75), PlayMemoryLimits.forTotal(mb(9_216)))
        assertEquals(limits(3.25, 1.75), PlayMemoryLimits.forTotal(mb(14_335)))
        assertEquals(limits(4.25, 2.00), PlayMemoryLimits.forTotal(mb(14_336)))
        assertEquals(limits(4.25, 2.00), PlayMemoryLimits.forTotal(mb(18_431)))
    }

    @Test fun `an 8 GB phone, as totalMem reports it, gets 2_25 GB in front and 1_5 GB behind`() {
        // A marketed 8 GB phone reports about 7.2–7.6 GiB (MemoryGate's KDoc).
        assertEquals(gb(1.5), PlayMemoryLimits.forTotal(gb(7.4))?.backgroundBytes)
        assertEquals(gb(2.25), PlayMemoryLimits.forTotal(gb(7.4))?.foregroundBytes)
        assertEquals(1_879_048_192L, PlayMemoryLimits.forTotal(gb(11.2))?.backgroundBytes)
    }
}
