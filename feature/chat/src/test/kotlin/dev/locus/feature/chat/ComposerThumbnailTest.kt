package dev.locus.feature.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import dev.locus.core.data.images.PixelBox
import dev.locus.core.data.images.SampleRounding
import dev.locus.core.data.images.decodeCovering
import dev.locus.core.data.images.decodeSampled
import dev.locus.core.data.images.sampleSize
import dev.locus.core.model.Part
import androidx.compose.ui.graphics.asAndroidBitmap
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.math.abs

/**
 * Attachment thumbnails on Android's real Bitmap code: decoded for the box they're drawn in (cropped to
 * fill it), so the short edge is never upscaled, and no larger than that box needs. Sizes are pixels at
 * 3× density: the composer's 40 dp square is 120, a message's 240 dp grid 720 with 6 between tiles, a
 * tool's 120 dp grid 360.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ComposerThumbnailTest {
    private val tmp: File = Files.createTempDirectory("thumb").toFile()

    @After
    fun cleanup() {
        tmp.deleteRecursively()
    }

    private fun picture(w: Int, h: Int): Part.Attachment {
        val file = File(tmp, "p-$w-$h.png")
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 90, 120)) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return Part.Attachment(file.name, "image/png", file.path, "", file.length())
    }

    /** What every thumbnail decoded before: a fixed inSampleSize of 4, whatever the picture's size. */
    private fun fixedQuarter(a: Part.Attachment) = BitmapFactory.decodeFile(a.path, BitmapFactory.Options().apply { inSampleSize = 4 })

    /** The first change's message thumbnail: the long edge kept at least the 720 px grid. */
    private fun longEdgeTo720(a: Part.Attachment): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(a.path, it) }
        val sample = sampleSize(bounds.outWidth, bounds.outHeight, 720, SampleRounding.KEEP_DETAIL)
        return BitmapFactory.decodeFile(a.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun bytes(b: androidx.compose.ui.graphics.ImageBitmap) = b.width * b.height * 4

    private fun assertCovers(b: androidx.compose.ui.graphics.ImageBitmap, w: Int, h: Int) =
        assertTrue(b.width >= w && b.height >= h, "${b.width}×${b.height} doesn't cover $w×$h")

    @Test
    fun `a composer thumbnail's short edge fills the square, far smaller than the old fixed quarter`() {
        val photo = picture(4000, 3000)
        val thumb = decodeThumbnail(photo, 120)!!
        // The square is cropped from the picture, so its short edge sets the sharpness: at least 120, never upscaled.
        assertTrue(minOf(thumb.width, thumb.height) >= 120)
        assertEquals(160 to 120, thumb.width to thumb.height)
        assertEquals(3_000_000, fixedQuarter(photo).byteCount)
        assertEquals(76_800, bytes(thumb))

        val screenshot = picture(1080, 2400)
        val tall = decodeThumbnail(screenshot, 120)!!
        assertTrue(minOf(tall.width, tall.height) >= 120)
        assertEquals(120 to 267, tall.width to tall.height)
        assertTrue(bytes(tall) * 4 < fixedQuarter(screenshot).byteCount)
    }

    @Test
    fun `a small picture is no longer cut to a quarter below the size it's drawn at`() {
        val a = picture(600, 400)
        assertEquals(150, fixedQuarter(a).width)
        // A message's single tile for a 3:2 picture is 720 × 480; 600 × 400 can't cover it, so it stays whole.
        assertEquals(600 to 400, decodeGridThumbnail(a, 1, 0, 720, 6)!!.let { it.width to it.height })
    }

    @Test
    fun `a tall screenshot in a message fills its tile with less than the first change used`() {
        val a = picture(1080, 2400)
        val thumb = decodeGridThumbnail(a, 1, 0, 720, 6)!!
        // The tile is 432 × 720 (the grid holds 0.45 : 1 at 0.6 : 1). Before: 270 × 600, upscaled 1.6× in it.
        assertEquals(270 to 600, fixedQuarter(a).let { it.width to it.height })
        assertEquals(540 to 1200, longEdgeTo720(a).let { it.width to it.height })
        // Only the centre the tile shows: 1080 × 1800 of it, at 1/2, scaled to the tile.
        assertEquals(432 to 720, thumb.width to thumb.height)
        assertCovers(thumb, 432, 720)
        assertEquals(1_244_160, bytes(thumb))
        assertTrue(bytes(thumb) < fixedQuarter(a).byteCount * 2)
    }

    @Test
    fun `a mid-size square costs a quarter of the first change alone, and no more than before in a grid`() {
        val a = picture(1439, 1439)
        val oldBytes = fixedQuarter(a).byteCount
        assertEquals(515_524, oldBytes)
        assertEquals(8_282_884, longEdgeTo720(a).byteCount)
        // Alone: the 720 px tile, no more (before, 360 px upscaled 2×).
        val alone = decodeGridThumbnail(a, 1, 0, 720, 6)!!
        assertEquals(720 to 720, alone.width to alone.height)
        // One of two: the 357 px tile, no more memory than before.
        val pair = decodeGridThumbnail(a, 2, 1, 720, 6)!!
        assertEquals(357 to 357, pair.width to pair.height)
        assertTrue(bytes(pair) <= oldBytes)
        // A tool's compact grid, one of two: 177 px.
        val tool = decodeGridThumbnail(a, 2, 0, 360, 6)!!
        assertEquals(177 to 177, tool.width to tool.height)
    }

    @Test
    fun `a long page capture is no blurrier than before`() {
        val a = picture(1080, 20_000)
        val old = fixedQuarter(a)
        assertEquals(270 to 5000, old.width to old.height)
        old.recycle()
        // The first change made it 67 px wide in a 432 px wide tile.
        assertEquals(67, longEdgeTo720(a).width)
        val thumb = decodeGridThumbnail(a, 1, 0, 720, 6)!!
        assertEquals(432, thumb.width)
        assertCovers(thumb, 432, 720)
    }

    /** A page capture whose centre (rows 9100 to 10900, what a 0.6 : 1 tile shows) is a red ramp, its width a green one. */
    private fun capture(): Part.Attachment {
        val file = File(tmp, "capture.png")
        val bitmap = Bitmap.createBitmap(1080, 20_000, Bitmap.Config.ARGB_8888)
        val row = IntArray(1080)
        for (y in 0 until 20_000) {
            val red = ((y - 9100) * 255 / 1800).coerceIn(0, 255)
            for (x in 0 until 1080) row[x] = Color.rgb(red, x * 255 / 1079, 60)
            bitmap.setPixels(row, 0, 1080, 0, y, 1080, 1)
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return Part.Attachment(file.name, "image/png", file.path, "", file.length())
    }

    @Test
    fun `a page capture taller than the tile decodes only the centre it shows, in less memory than before`() {
        val a = capture()
        val thumb = decodeGridThumbnail(a, 1, 0, 720, 6)!!
        assertEquals(432 to 720, thumb.width to thumb.height)
        assertCovers(thumb, 432, 720)
        // Before: 270 × 5000 (5.4 MB); the whole capture at the cover sample would be 432 × 8000 (13.8 MB).
        assertEquals(1_244_160, bytes(thumb))
        assertTrue(bytes(thumb) < 270 * 5000 * 4)

        // The same picture as the whole decode at that sample, cropped to its centre as ContentScale.Crop draws it.
        val whole = BitmapFactory.decodeFile(a.path, BitmapFactory.Options().apply { inSampleSize = 2 })
        val centre = Bitmap.createScaledBitmap(Bitmap.createBitmap(whole, 0, (whole.height - 900) / 2, 540, 900), 432, 720, true)
        whole.recycle()
        val got = thumb.asAndroidBitmap()
        for (y in listOf(1, 90, 180, 360, 540, 700, 718)) {
            for (x in listOf(1, 100, 216, 330, 430)) {
                val e = centre.getPixel(x, y)
                val g = got.getPixel(x, y)
                assertTrue(
                    abs(Color.red(e) - Color.red(g)) <= 4 && abs(Color.green(e) - Color.green(g)) <= 4,
                    "($x, $y): ${Integer.toHexString(g)} for ${Integer.toHexString(e)}",
                )
            }
        }
    }

    @Test
    fun `when the region decoder can't read a picture it is decoded whole, as before this`() {
        val a = picture(1080, 20_000)
        val whole = decodeCovering(a.path, UNKNOWN_SIZE_SAMPLE, region = { null }) { _, _ -> PixelBox(432, 720) }!!
        assertEquals(432 to 8000, whole.width to whole.height)
    }

    @Test
    fun `a picture whose size can't be read first is still decoded, as before`() {
        val made = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        val samples = mutableListOf<Int>()
        val decoded = decodeCovering(fallbackSample = 4, box = { _, _ -> PixelBox(120, 120) }) { options ->
            if (options.inJustDecodeBounds) null else made.also { samples += options.inSampleSize }
        }
        assertEquals(made, decoded)
        assertEquals(listOf(4), samples)
        // The attached photo and the chat file thumbnails decoded such a picture whole.
        samples.clear()
        assertEquals(made, decodeSampled(1568, SampleRounding.KEEP_DETAIL, fallbackSample = 1) { o -> if (o.inJustDecodeBounds) null else made.also { samples += o.inSampleSize } })
        assertEquals(listOf(1), samples)
        // With no fallback (the full-screen viewers, which never had one) there's nothing.
        assertNull(decodeCovering(fallbackSample = null, box = { _, _ -> PixelBox(120, 120) }) { null })
        assertNull(decodeSampled(2048, SampleRounding.WITHIN) { o -> if (o.inJustDecodeBounds) null else made })
    }

    @Test
    fun `other files and missing ones have no thumbnail`() {
        assertNull(decodeThumbnail(Part.Attachment("a.txt", "text/plain", File(tmp, "a.txt").path, "", 0), 120))
        assertNull(decodeThumbnail(Part.Attachment("gone.png", "image/png", File(tmp, "gone.png").path, "", 0), 120))
        assertNull(decodeGridThumbnail(Part.Attachment("gone.png", "image/png", File(tmp, "gone.png").path, "", 0), 1, 0, 720, 6))
    }
}
