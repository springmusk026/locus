package dev.locus.core.integrations

import dev.locus.core.integrations.publish.AiMarks
import dev.locus.core.integrations.publish.AiXmp
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import javax.imageio.ImageIO
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The machine-readable mark in shared pictures and PDFs (docs/design/ai-marks.md). */
class AiXmpTest {
    private val latin = Charsets.ISO_8859_1

    /** What an XMP reader finds: IPTC's property in its own namespace. */
    private fun sourceType(xmp: ByteArray): String {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(xmp))
            .getElementsByTagNameNS("http://iptc.org/std/Iptc4xmpExt/2008-02-29/", "DigitalSourceType").item(0).textContent
    }

    @Test
    fun `a picture says it in XMP and still shows the same pixels`() {
        val picture = BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB).apply { setRGB(1, 1, 0x2f6f4f) }
        val png = ByteArrayOutputStream().also { ImageIO.write(picture, "png", it) }.toByteArray()
        val marked = AiXmp.png(png)

        val chunk = ByteBuffer.wrap(marked, 33, marked.size - 33)
        val body = ByteArray(chunk.getInt() + 4).also { chunk.get(it) }
        assertEquals(CRC32().apply { update(body) }.value.toInt(), chunk.getInt())
        val head = "iTXtXML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000"
        assertEquals(head, String(body, 0, head.length, latin))
        assertEquals(AiMarks.IPTC_AI, sourceType(body.copyOfRange(head.length, body.size)))
        assertContentEquals(png, marked.copyOfRange(0, 33) + marked.copyOfRange(marked.size - chunk.remaining(), marked.size), "nothing else changed")

        val read = ImageIO.read(ByteArrayInputStream(marked))
        assertEquals(picture.getRGB(1, 1), read.getRGB(1, 1))
    }

    @Test
    fun `a chat's PDF names the packet in its catalog, and the pages stay as they were`() {
        val pdf = androidPdf()
        val marked = AiXmp.pdf(pdf)
        assertContentEquals(pdf, marked.copyOf(pdf.size), "an incremental update leaves the original bytes")

        val text = String(marked, latin)
        val table = text.substringAfterLast("startxref\n").substringBefore('\n').toInt()
        val section = Regex("xref\n(\\d+) 1\n(\\d{10}) 00000 n \n(\\d+) 1\n(\\d{10}) 00000 n \n").matchAt(text, table)!!.groupValues
        val (catalogObject, catalogAt) = section.drop(1)
        val (packetObject, packetAt) = section.drop(3)
        val catalog = text.substring(catalogAt.toInt()).substringBefore("endobj")
        assertTrue(catalog.startsWith("$catalogObject 0 obj\n<<"), catalog)
        assertTrue("/Metadata $packetObject 0 R" in catalog && "/Type /Catalog" in catalog && "/Pages 1 0 R" in catalog, catalog)
        val packet = text.substring(packetAt.toInt())
        assertTrue(packet.startsWith("$packetObject 0 obj\n<</Type /Metadata /Subtype /XML /Length "), packet.take(80))
        val start = packetAt.toInt() + packet.indexOf("stream\n") + 7
        assertEquals(AiXmp.IPTC_MIX, sourceType(marked.copyOfRange(start, start + packet.substringAfter("/Length ").substringBefore(">>").toInt())))

        val old = String(pdf, latin).substringAfterLast("startxref\n").substringBefore('\n')
        val trailer = text.substring(table).substringAfter("trailer\n")
        assertTrue("/Size 7" in trailer && "/Root 5 0 R" in trailer && "/Info 4 0 R" in trailer && "/Prev $old>>" in trailer, trailer)
    }

    @Test
    fun `a file of another shape comes back as it was`() {
        val odd = listOf("", "not a picture or a document", "\u0089PNG\r\n\u001a\nshort", "%PDF-1.4\ntrailer\n<</Size 9\n/Root 3 0 R>>\nstartxref\n4000000000\n%%EOF\n")
        val pdf = String(androidPdf(), latin)
        val changed = listOf(pdf.replace("/Type /Catalog", "/Type /Catalog\n/Metadata 9 0 R"), pdf.replace("xref\n0 6", "xref\n0 5"), pdf.dropLast(8), AiXmp.pdf(androidPdf()).toString(latin))
        (odd + changed).map { it.toByteArray(latin) }.forEach { file ->
            assertContentEquals(file, AiXmp.pdf(file))
            assertContentEquals(file, AiXmp.png(file))
        }
    }

    /** One page as Skia's SkPDFDocument lays it out, which is what Android's PdfDocument writes. */
    private fun androidPdf(): ByteArray {
        val content = "0 0 0 rg 20 20 60 30 re f"
        val objects = listOf(
            "<</Type /Pages\n/Count 1\n/Kids [2 0 R]>>",
            "<</Type /Page\n/Parent 1 0 R\n/MediaBox [0 0 100 100]\n/Contents 3 0 R\n/Resources <<>>>>",
            "<</Length ${content.length}>> stream\n$content\nendstream",
            "<</Producer (Skia/PDF m140)>>",
            "<</Type /Catalog\n/Pages 1 0 R>>",
        )
        val out = StringBuilder("%PDF-1.4\n%\u00d3\u00eb\u00e9\u00e1\n")
        val offsets = objects.mapIndexed { i, body -> out.length.also { out.append("${i + 1} 0 obj\n$body\nendobj\n") } }
        val table = out.length
        out.append("xref\n0 6\n0000000000 65535 f \n")
        offsets.forEach { out.append(it.toString().padStart(10, '0')).append(" 00000 n \n") }
        out.append("trailer\n<</Size 6\n/Root 5 0 R\n/Info 4 0 R>>\nstartxref\n$table\n%%EOF\n")
        return out.toString().toByteArray(latin)
    }
}
