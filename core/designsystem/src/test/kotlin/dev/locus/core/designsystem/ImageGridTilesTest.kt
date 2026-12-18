package dev.locus.core.designsystem

import androidx.compose.ui.unit.IntSize
import org.junit.Test
import kotlin.test.assertEquals

/** The pixel size [ImageGrid] draws each picture at ([imageGridTilePx]), so a thumbnail is decoded for that box. */
class ImageGridTilesTest {
    // 240 dp and 2 dp at 3×.
    private val size = 720
    private val gap = 6

    @Test
    fun `one picture keeps its shape, clamped like the grid clamps it`() {
        assertEquals(IntSize(720, 540), imageGridTilePx(1, 0, 4000, 3000, size, gap))
        assertEquals(IntSize(720, 720), imageGridTilePx(1, 0, 1439, 1439, size, gap))
        // A tall screenshot or page capture is held at 0.6 wide for 1 high; a panorama at 1.8.
        assertEquals(IntSize(432, 720), imageGridTilePx(1, 0, 1080, 2400, size, gap))
        assertEquals(IntSize(432, 720), imageGridTilePx(1, 0, 1080, 20_000, size, gap))
        assertEquals(IntSize(720, 400), imageGridTilePx(1, 0, 9000, 1000, size, gap))
        // Size not known yet: a square, as the grid draws it.
        assertEquals(IntSize(720, 720), imageGridTilePx(1, 0, -1, -1, size, gap))
    }

    @Test
    fun `two and four or more are half-width squares`() {
        assertEquals(IntSize(357, 357), imageGridTilePx(2, 1, 1080, 2400, size, gap))
        assertEquals(IntSize(357, 357), imageGridTilePx(5, 3, 4000, 3000, size, gap))
    }

    @Test
    fun `three are one large tile and two small ones`() {
        assertEquals(IntSize(476, 480), imageGridTilePx(3, 0, 4000, 3000, size, gap))
        assertEquals(IntSize(238, 237), imageGridTilePx(3, 2, 4000, 3000, size, gap))
    }

    @Test
    fun `the compact grid is the same layout at its own size`() {
        // 120 dp at 3×.
        assertEquals(IntSize(360, 360), imageGridTilePx(1, 0, 800, 800, 360, gap))
        assertEquals(IntSize(177, 177), imageGridTilePx(2, 0, 800, 800, 360, gap))
    }
}
