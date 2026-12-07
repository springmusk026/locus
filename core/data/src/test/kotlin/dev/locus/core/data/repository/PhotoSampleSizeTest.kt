package dev.locus.core.data.repository

import org.junit.Test
import kotlin.test.assertEquals

/** A huge pasted or picked photo is decoded already subsampled, never at full size ([photoSampleSize]). */
class PhotoSampleSizeTest {
    @Test
    fun `a huge photo decodes subsampled but still at least the attached size`() {
        // 8160 × 6120 (50 MP): 1/4 gives 2040 px, still above the 1568 px edge; 1/8 would be too small.
        assertEquals(4, photoSampleSize(8160, 6120))
        assertEquals(2, photoSampleSize(4000, 3000))
        assertEquals(2, photoSampleSize(3000, 4000))
    }

    @Test
    fun `a small photo or an unknown size decodes whole`() {
        assertEquals(1, photoSampleSize(3135, 2000))
        assertEquals(1, photoSampleSize(1080, 2400))
        assertEquals(1, photoSampleSize(-1, -1))
    }
}
