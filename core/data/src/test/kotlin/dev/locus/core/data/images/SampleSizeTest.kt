package dev.locus.core.data.images

import dev.locus.core.agent.tools.ImageFiles
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The one power-of-two subsampling every picture decode uses ([sampleSize], [coverSampleSize]), each way it rounds. */
class SampleSizeTest {
    /** Picture sizes as they come: photos, screenshots, page captures, panoramas, small graphics. */
    private val sizes = listOf(
        64 to 48, 400 to 300, 600 to 400, 1080 to 2400, 1439 to 1439, 1440 to 1440, 2000 to 3135,
        3000 to 4000, 3136 to 1960, 4000 to 3000, 6272 to 4000, 8160 to 6120, 1080 to 20_000, 12_000 to 2000,
    )
    private val edges = listOf(120, 357, 720, 1568, 2048, 4096)

    @Test
    fun `keep detail picks the largest sample that still leaves the long edge at least the wanted one`() {
        // 8160 × 6120 (50 MP) toward 1568: 1/4 gives 2040, 1/8 would give 1020.
        assertEquals(4, sampleSize(8160, 6120, 1568, SampleRounding.KEEP_DETAIL))
        assertEquals(2, sampleSize(3000, 4000, 1568, SampleRounding.KEEP_DETAIL))
        // Exactly twice the edge halves; one pixel less doesn't.
        assertEquals(2, sampleSize(3136, 1960, 1568, SampleRounding.KEEP_DETAIL))
        assertEquals(1, sampleSize(3135, 1960, 1568, SampleRounding.KEEP_DETAIL))
        assertEquals(1, sampleSize(400, 300, 1568, SampleRounding.KEEP_DETAIL))
    }

    @Test
    fun `within picks the smallest sample that brings the long edge to at most the wanted one`() {
        assertEquals(1, sampleSize(4096, 100, 4096, SampleRounding.WITHIN))
        assertEquals(2, sampleSize(4097, 100, 4096, SampleRounding.WITHIN))
        assertEquals(4, sampleSize(6000, 8000, 2048, SampleRounding.WITHIN))
        assertEquals(1, sampleSize(1080, 2400, 4096, SampleRounding.WITHIN))
    }

    @Test
    fun `cover picks the largest sample that still leaves the short edge at least the wanted one`() {
        // A 40 dp square at 3×: 4000 × 3000 by 16 is 250 × 187; by 32 the short edge would be 93.
        assertEquals(16, sampleSize(4000, 3000, 120, SampleRounding.COVER))
        assertEquals(8, sampleSize(1080, 2400, 120, SampleRounding.COVER))
        assertEquals(1, sampleSize(600, 400, 720, SampleRounding.COVER))
        // A box of its own shape: both edges must stay at least the box's.
        assertEquals(2, coverSampleSize(1080, 2400, 432, 720))
        assertEquals(2, coverSampleSize(1080, 20_000, 432, 720))
        assertEquals(4, coverSampleSize(1439, 1439, 357, 357))
        assertEquals(1, coverSampleSize(1439, 1439, 720, 720))
    }

    @Test
    fun `an unknown size or edge decodes whole`() {
        SampleRounding.entries.forEach { r ->
            assertEquals(1, sampleSize(-1, -1, 1568, r))
            assertEquals(1, sampleSize(0, 0, 1568, r))
            assertEquals(1, sampleSize(4000, 3000, 0, r))
        }
        assertEquals(1, coverSampleSize(-1, -1, 120, 120))
        assertEquals(1, coverSampleSize(4000, 3000, 0, 0))
    }

    @Test
    fun `each mode keeps its promise on real picture sizes`() {
        for ((w, h) in sizes) {
            for (edge in edges) {
                val long = maxOf(w, h)
                val short = minOf(w, h)
                val within = sampleSize(w, h, edge, SampleRounding.WITHIN)
                assertTrue(long / within <= edge || within == 1 && long <= edge, "within $w×$h → ${long / within} over $edge")
                assertTrue(within == 1 || long / (within / 2) > edge, "within $w×$h by $within: half would do")
                val keep = sampleSize(w, h, edge, SampleRounding.KEEP_DETAIL)
                assertTrue(long / keep >= minOf(edge, long), "keep detail $w×$h → ${long / keep} under $edge")
                assertTrue(long / (keep * 2) < edge, "keep detail $w×$h by $keep: twice would do")
                val cover = sampleSize(w, h, edge, SampleRounding.COVER)
                assertTrue(short / cover >= minOf(edge, short), "cover $w×$h → short ${short / cover} under $edge")
                assertTrue(short / (cover * 2) < edge, "cover $w×$h by $cover: twice would do")
            }
        }
    }

    @Test
    fun `a box is covered on both edges, by the largest sample that does it`() {
        for ((w, h) in sizes) {
            for ((bw, bh) in listOf(120 to 120, 357 to 357, 432 to 720, 720 to 540, 476 to 480, 238 to 237)) {
                val s = coverSampleSize(w, h, bw, bh)
                if (w >= bw && h >= bh) assertTrue(w / s >= bw && h / s >= bh, "$w×$h by $s doesn't cover $bw×$bh")
                assertTrue(w / (s * 2) < bw || h / (s * 2) < bh, "$w×$h by $s: twice would still cover $bw×$bh")
            }
        }
    }

    @Test
    fun `each mode samples the same as the copy it replaced`() {
        for ((w, h) in sizes) {
            for (edge in edges + ImageFiles.MAX_EDGE) {
                // view_image, the attached photo and the chat file thumbnails: `while (long / (s * 2) >= edge) s *= 2`.
                var keep = 1
                while (maxOf(w, h) / (keep * 2) >= edge) keep *= 2
                assertEquals(keep, sampleSize(w, h, edge, SampleRounding.KEEP_DETAIL), "keep detail $w×$h $edge")
                // The workspace viewer and a picture full screen: `while (long / s > edge) s *= 2`.
                var within = 1
                while (maxOf(w, h) / within > edge) within *= 2
                assertEquals(within, sampleSize(w, h, edge, SampleRounding.WITHIN), "within $w×$h $edge")
                // Cover: the keep-detail loop on the short edge.
                var cover = 1
                while (minOf(w, h) / (cover * 2) >= edge) cover *= 2
                assertEquals(cover, sampleSize(w, h, edge, SampleRounding.COVER), "cover $w×$h $edge")
            }
        }
    }
}
