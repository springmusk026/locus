package dev.locus.feature.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.ImageFiles
import dev.locus.core.data.images.AndroidImagePreparer
import java.io.ByteArrayOutputStream
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * view_image's decoder on Android's real Bitmap code (native graphics). It lives in core/data, which has
 * no Robolectric; this module's tests already run it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class AndroidImagePreparerTest {
    private val preparer = AndroidImagePreparer()

    private fun encoded(w: Int, h: Int, format: Bitmap.CompressFormat, draw: (Bitmap) -> Unit = { it.eraseColor(Color.rgb(40, 90, 120)) }): ByteArray {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also(draw)
        return ByteArrayOutputStream().also { bitmap.compress(format, 90, it) }.toByteArray()
    }

    @Test
    fun `a large screenshot is scaled to the long edge and stays PNG`() {
        val image = preparer.prepare(encoded(3136, 1960, Bitmap.CompressFormat.PNG), "image/png")
        assertEquals("image/png", image.mimeType)
        assertEquals(1568, image.width)
        assertEquals(980, image.height)
        assertEquals(3136 to 1960, image.sourceWidth to image.sourceHeight)
        val back = BitmapFactory.decodeByteArray(image.bytes, 0, image.bytes.size)
        assertEquals(1568, back.width)
    }

    @Test
    fun `a small image keeps its size`() {
        val image = preparer.prepare(encoded(400, 300, Bitmap.CompressFormat.JPEG), "image/jpeg")
        assertEquals(400 to 300, image.width to image.height)
        assertEquals(image.width to image.height, image.sourceWidth to image.sourceHeight)
    }

    @Test
    fun `a noisy picture whose PNG is over a megabyte becomes JPEG under the cap`() {
        val random = java.util.Random(7)
        val bytes = encoded(1500, 1500, Bitmap.CompressFormat.PNG) { b ->
            val pixels = IntArray(b.width * b.height) { random.nextInt() or 0xFF000000.toInt() }
            b.setPixels(pixels, 0, b.width, 0, 0, b.width, b.height)
        }
        val image = preparer.prepare(bytes, "image/png")
        assertEquals("image/jpeg", image.mimeType)
        assertTrue(image.bytes.size <= ImageFiles.MAX_BYTES)
        assertTrue(image.bytes[0] == 0xFF.toByte() && image.bytes[1] == 0xD8.toByte())
    }

    @Test
    fun `bytes that don't decode are refused with a reason`() {
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(64)
        assertFailsWith<ToolException> { preparer.prepare(bytes, "image/png") }
    }

    @Test
    fun `a picture's size is read from its header alone`() {
        assertEquals(400 to 300, preparer.bounds(encoded(400, 300, Bitmap.CompressFormat.PNG)))
        // A header that claims 20000 × 20000 with no pixels behind it: the size, without decoding 400 million pixels.
        val header = encoded(4, 4, Bitmap.CompressFormat.PNG).let { png ->
            val ihdr = java.nio.ByteBuffer.wrap(png.copyOf())
            ihdr.putInt(16, 20_000).putInt(20, 20_000)
            val crc = java.util.zip.CRC32().apply { update(ihdr.array(), 12, 17) }
            ihdr.putInt(29, crc.value.toInt())
            ihdr.array()
        }
        assertEquals(20_000 to 20_000, preparer.bounds(header))
        assertEquals(null, preparer.bounds("<svg/>".toByteArray()))
    }

    @Test
    fun `a photo its EXIF data turns comes back upright and says so`() {
        val jpeg = encoded(400, 300, Bitmap.CompressFormat.JPEG)
        // An APP1 segment with one TIFF entry: orientation (0x0112), a short, 6 (turn right).
        val tiff = byteArrayOf(0x4D, 0x4D, 0, 42, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0)
        val body = "Exif\u0000\u0000".toByteArray() + tiff
        val turned = preparer.prepare(jpeg.copyOf(2) + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, (body.size + 2).toByte()) + body + jpeg.copyOfRange(2, jpeg.size), "image/jpeg")
        assertEquals(300 to 400, turned.width to turned.height)
        assertTrue(turned.turned)
        assertFalse(preparer.prepare(jpeg, "image/jpeg").turned)
    }

    @Test
    fun `a reply's picture too large for a page goes on it as a smaller copy with the AI mark`() {
        val random = java.util.Random(7)
        val large = encoded(1800, 1000, Bitmap.CompressFormat.PNG) { b ->
            b.setPixels(IntArray(b.width * b.height) { random.nextInt() or 0xFF000000.toInt() }, 0, b.width, 0, 0, b.width, b.height)
        }
        assertTrue(large.size > 3 * 1024 * 1024)
        val file = java.io.File.createTempFile("reply", ".png").apply { writeBytes(large) }
        val picture = dev.locus.core.model.Part.Attachment("image-1.png", "image/png", file.path, "image-1.png", file.length())
        val reader = dev.locus.core.llm.AttachmentReader.NoFollow
        assertEquals(null, PublishViewModel.dataUrl(picture, reader))
        val url = PublishViewModel.replyDataUrl(picture, reader, preparer)!!
        val bytes = java.util.Base64.getDecoder().decode(url.substringAfter("base64,"))
        assertTrue(url.startsWith("data:image/jpeg;"))
        assertEquals(1568, BitmapFactory.decodeByteArray(bytes, 0, bytes.size).width)
        assertTrue(dev.locus.core.integrations.publish.AiMarks.IPTC_AI in String(bytes, Charsets.ISO_8859_1))
        // It can't be made smaller: the page names it instead.
        assertEquals(null, PublishViewModel.replyDataUrl(picture, reader, dev.locus.core.agent.tools.ImagePreparer.NONE))
        file.delete()
    }
}
