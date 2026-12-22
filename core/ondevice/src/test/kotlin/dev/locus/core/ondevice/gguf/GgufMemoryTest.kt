package dev.locus.core.ondevice.gguf

import dev.locus.core.ondevice.DeviceMemory
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The second budget (#658): anonymous memory against Play's background limit for the phone's tier. */
class GgufMemoryTest {
    private val mib = 1024L * 1024
    private val gib = 1024 * mib
    private fun phone(gb: Long) = DeviceMemory(gb * gib, null, gb * gib / 2, false)
    private val unknown = DeviceMemory(0, null, 0, false)

    /** Qwen2.5 1.5B's shape: 28 layers × 2 KV heads × (128 + 128) × 2 bytes = 28 KiB a token. */
    private val smallKv = 28L * 2 * 256 * 2

    @Test fun `types llama_cpp repacks on arm64 count in full, as does an unknown quantisation`() {
        listOf("Q4_0", "Q4_K_M", "Q4_K_S", "Q4_K_XL", "Q5_K_M", "Q5_K_S", "Q6_K", "Q8_0", "IQ4_NL", "MXFP4_MOE", "Q1_0", "q4_k_m", "NVFP4", "SOMETHING_NEW", null)
            .forEach { assertEquals(1.0, GgufMemory.repackedShare(it), it) }
    }

    @Test fun `types it leaves in the file-backed mapping count nothing`() {
        listOf("F16", "BF16", "F32", "bf16", "Q4_1", "Q5_0", "Q5_1", "IQ1_S", "IQ1_M", "IQ2_XXS", "IQ2_XS", "IQ2_S", "IQ2_M", "IQ3_XXS", "IQ3_XS", "IQ3_S", "IQ3_M", "IQ4_XS", "iq4_xs", "TQ1_0", "TQ2_0")
            .forEach { assertEquals(0.0, GgufMemory.repackedShare(it), it) }
    }

    @Test fun `Q2_K and Q3_K mixes count half`() {
        listOf("Q2_K", "Q2_K_S", "Q2_K_L", "Q2_K_XL", "Q3_K_S", "Q3_K_M", "Q3_K_L", "Q3_K_XL", "q3_k_m")
            .forEach { assertEquals(0.5, GgufMemory.repackedShare(it), it) }
    }

    @Test fun `the anonymous estimate is the repacked weights, the KV cache, the overhead and Locus itself`() {
        val file = 1_000 * mib
        val rest = smallKv * 8_192 + GgufMemory.OVERHEAD_BYTES + (file * GgufMemory.OVERHEAD_SHARE).toLong() + GgufMemory.APP_ANON_BYTES
        assertEquals(file + rest, GgufMemory.anonymousEstimate(file, "Q4_K_M", smallKv, 8_192))
        assertEquals(file / 2 + rest, GgufMemory.anonymousEstimate(file, "Q3_K_M", smallKv, 8_192))
        assertEquals(rest, GgufMemory.anonymousEstimate(file, "IQ3_M", smallKv, 8_192))
        assertEquals(250 * mib, GgufMemory.APP_ANON_BYTES)
        assertTrue(GgufMemory.anonymousEstimate(file, null, smallKv, 8_192) > GgufMemory.estimate(file, smallKv, 8_192))
    }

    @Test fun `a shorter context that gets under the background limit is chosen`() {
        // 8 GB phone, 1.5 GiB background limit. 600 MiB of Q4_K_M at 16K: 600 + 448 + 300 + 30 + 250 = 1628 MiB, over;
        // at 8K: 600 + 224 + 580 = 1404 MiB, under. The 65 % rule alone would give 16K.
        assertEquals(8_192, GgufMemory.chooseContext(32_768, 600 * mib, smallKv, phone(8), "Q4_K_M"))
        // 400 MiB at 112 KiB a token: only 4K gets under (400 + 448 + 300 + 20 + 250 = 1418 MiB).
        assertEquals(4_096, GgufMemory.chooseContext(32_768, 400 * mib, 112L * 1024, phone(8), "Q4_K_M"))
        // Already under at 16K: unchanged.
        assertEquals(16_384, GgufMemory.chooseContext(32_768, 400 * mib, smallKv, phone(8), "Q4_K_M"))
    }

    @Test fun `the quantisation decides whether the context has to shrink`() {
        // The same 600 MiB file as above: not repacked (IQ3_M, 1028 MiB at 16K) or half (Q3_K_M, 1328 MiB), it fits at 16K.
        assertEquals(16_384, GgufMemory.chooseContext(32_768, 600 * mib, smallKv, phone(8), "IQ3_M"))
        assertEquals(16_384, GgufMemory.chooseContext(32_768, 600 * mib, smallKv, phone(8), "Q3_K_M"))
        // 1500 MiB of Q2_K: half repacked, it gets under only at 4K (750 + 112 + 300 + 75 + 250 = 1487 MiB) ...
        assertEquals(4_096, GgufMemory.chooseContext(32_768, 1_500 * mib, smallKv, phone(8), "Q2_K"))
        // ... while the same size of Q4_K_M never does, so it keeps 16K.
        assertEquals(16_384, GgufMemory.chooseContext(32_768, 1_500 * mib, smallKv, phone(8), "Q4_K_M"))
    }

    @Test fun `when no context gets under the limit the 65 percent choice stands`() {
        // 2 GB of weights alone are over 1.5 GiB: a shorter context wouldn't make it fit.
        assertEquals(16_384, GgufMemory.chooseContext(131_072, 2_000_000_000L, 114_688L, phone(8), "Q4_K_M"))
        assertEquals(8_192, GgufMemory.chooseContext(131_072, 2_000_000_000L, 114_688L, phone(6), "Q4_K_M"))
    }

    @Test fun `phones outside Play's tiers and unknown memory are unchanged`() {
        assertEquals(16_384, GgufMemory.chooseContext(32_768, 600 * mib, smallKv, phone(24), "Q4_K_M"))
        assertEquals(16_384, GgufMemory.chooseContext(32_768, 600 * mib, smallKv, phone(3), "Q4_K_M"))
        assertEquals(16_384, GgufMemory.chooseContext(32_768, 600 * mib, smallKv, unknown, "Q4_K_M"))
    }

    @Test fun `the background warning is there only when the model goes over the limit`() {
        val big = assertNotNull(GgufMemory.backgroundWarning(2_000_000_000L, "Q4_K_M", 114_688L, 16_384, phone(8)))
        assertEquals((1.5 * gib).toLong(), big.ceilingBytes)
        assertEquals(GgufMemory.anonymousEstimate(2_000_000_000L, "Q4_K_M", 114_688L, 16_384), big.anonymousBytes)
        assertEquals("1.5", big.limitGb)
        assertTrue("apps on this phone should stay under 1.5 GB" in big.english(), big.english())
        assertTrue("stays within it" !in big.english())
        assertNull(GgufMemory.backgroundWarning(400 * mib, "Q4_K_M", smallKv, 16_384, phone(8)))
        // The same 2 GB file as IQ3_M stays in the file mapping: 1792 + 300 + 95 + 250 MiB is still over at 16K, but at 4K
        // (448 MiB of KV) it is under.
        assertNull(GgufMemory.backgroundWarning(2_000_000_000L, "IQ3_M", 114_688L, 4_096, phone(8)))
        assertNull(GgufMemory.backgroundWarning(2_000_000_000L, "Q4_K_M", 114_688L, 16_384, phone(24)), "no limit for this tier")
        assertNull(GgufMemory.backgroundWarning(2_000_000_000L, "Q4_K_M", 114_688L, 16_384, unknown))
    }

    @Test fun `Play's limits are written with up to two decimals`() {
        assertEquals("1.75", BackgroundMemoryWarning.limitGb((1.75 * gib).toLong()))
        assertEquals("1.5", BackgroundMemoryWarning.limitGb((1.5 * gib).toLong()))
        assertEquals("2", BackgroundMemoryWarning.limitGb(2 * gib))
    }
}
