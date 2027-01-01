package dev.locus.core.integrations

import dev.locus.core.integrations.publish.AiMarks
import dev.locus.core.integrations.publish.AiPictureMark
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The AI mark in a picture a model made (docs/design/ai-marks.md, "Pictures a model made"). */
class AiPictureMarkTest {
    private fun picture(format: String): ByteArray {
        val image = BufferedImage(16, 9, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 16) for (y in 0 until 9) image.setRGB(x, y, x * 4000 + y)
        return ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
    }

    private fun pixels(bytes: ByteArray) = ImageIO.read(ByteArrayInputStream(bytes)).let { it.getRGB(0, 0, it.width, it.height, null, 0, it.width) }
    private fun text(bytes: ByteArray) = String(bytes, Charsets.ISO_8859_1)
    private fun count(bytes: ByteArray, what: String) = Regex.fromLiteral(what).findAll(text(bytes)).count()

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val body = type.toByteArray(Charsets.ISO_8859_1) + data
        return ByteBuffer.allocate(body.size + 8).putInt(data.size).put(body).putInt(CRC32().apply { update(body) }.value.toInt()).array()
    }

    private fun segment(marker: Int, data: ByteArray) = byteArrayOf(0xFF.toByte(), marker.toByte(), ((data.size + 2) shr 8).toByte(), (data.size + 2).toByte()) + data

    /** [png] with [chunk] after its header chunk. */
    private fun with(png: ByteArray, chunk: ByteArray) = png.copyOf(33) + chunk + png.copyOfRange(33, png.size)

    /** [jpeg] with [segment] after its JFIF header. */
    private fun withSegment(jpeg: ByteArray, segment: ByteArray): ByteArray {
        val after = 4 + (jpeg[4].toInt() and 0xFF shl 8 or (jpeg[5].toInt() and 0xFF))
        return jpeg.copyOf(after) + segment + jpeg.copyOfRange(after, jpeg.size)
    }

    @Test
    fun `a PNG and a JPEG get one mark and keep every pixel`() {
        for (format in listOf("png", "jpg")) {
            val made = picture(format)
            val marked = AiPictureMark.mark(made)
            assertEquals(1, count(marked, "DigitalSourceType>${AiMarks.IPTC_AI}"), format)
            assertContentEquals(pixels(made), pixels(marked), format)
            // Marking what is marked changes nothing.
            assertSame(marked, AiPictureMark.mark(marked), format)
        }
        // In a JPEG the packet comes after the JFIF header, in a segment whose length is right.
        val jpeg = AiPictureMark.mark(picture("jpg"))
        assertEquals("JFIF", text(jpeg).substring(6, 10))
        assertTrue(text(jpeg).startsWith("http://ns.adobe.com/xap/1.0/\u0000<?xpacket", 24))
    }

    @Test
    fun `a picture that says so itself stays as it came`() {
        val png = picture("png")
        val jpeg = picture("jpg")
        val own = "http://ns.adobe.com/xap/1.0/\u0000<x>DigitalSourceType</x>".toByteArray(Charsets.ISO_8859_1)
        listOf(
            with(png, chunk("caBX", ByteArray(20))),
            with(png, chunk("iTXt", "XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000DigitalSourceType".toByteArray(Charsets.ISO_8859_1))),
            withSegment(jpeg, segment(0xEB, ByteArray(20))),
            withSegment(jpeg, segment(0xE1, own)),
        ).forEachIndexed { i, file -> assertSame(file, AiPictureMark.mark(file), "$i") }
    }

    @Test
    fun `other XMP gives way, so a file has one packet`() {
        val png = AiPictureMark.mark(with(picture("png"), chunk("iTXt", "XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000<old/>".toByteArray(Charsets.ISO_8859_1))))
        val jpeg = AiPictureMark.mark(withSegment(picture("jpg"), segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<old/>".toByteArray(Charsets.ISO_8859_1))))
        for (file in listOf(png, jpeg)) {
            assertEquals(0, count(file, "<old/>"))
            assertEquals(1, count(file, AiMarks.IPTC_AI))
            assertEquals(16, ImageIO.read(ByteArrayInputStream(file)).width)
        }
    }

    @Test
    fun `a file of another shape comes back as it was`() {
        val png = picture("png")
        val jpeg = picture("jpg")
        val long = png.copyOf().also { it[33] = 0x7F }
        listOf(ByteArray(0), byteArrayOf(1), "GIF89a....".toByteArray(), png.copyOf(20), png.copyOf(png.size - 3), long, jpeg.copyOf(3), jpeg.copyOf(12))
            .forEachIndexed { i, file -> assertSame(file, AiPictureMark.mark(file), "$i") }
    }

    @Test
    fun `a file of far more pieces than a picture has comes back as it was`() {
        val jpeg = picture("jpg")
        val empty = segment(0xFE, ByteArray(0))
        fun filled(n: Int) = withSegment(jpeg, ByteArray(n * empty.size) { empty[it % empty.size] })
        val many = filled(6_000)
        assertSame(many, AiPictureMark.mark(many))
        assertEquals(1, count(AiPictureMark.mark(filled(100)), AiMarks.IPTC_AI))
    }
}
