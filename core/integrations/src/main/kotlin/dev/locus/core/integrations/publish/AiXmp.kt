package dev.locus.core.integrations.publish

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * The mark that says, for machines, that an AI wrote what a shared picture or PDF holds (docs/design/ai-marks.md): an
 * XMP packet with IPTC's `Iptc4xmpExt:DigitalSourceType`, written into the finished file by hand. A file of a shape this
 * doesn't know comes back as it was: a missing mark is better than a file that doesn't open.
 */
object AiXmp {
    /** IPTC's term for a mix of parts of which at least one is a generative model's: a chat, which the user wrote part of. */
    const val IPTC_MIX = "http://cv.iptc.org/newscodes/digitalsourcetype/compositeSynthetic"

    /** The XMP packet: [sourceType] (one of IPTC's identifiers) and the program that made the file. No model, name or date. */
    internal fun packet(sourceType: String): String =
        "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n" +
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description rdf:about=\"\" xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\" xmlns:Iptc4xmpExt=\"http://iptc.org/std/Iptc4xmpExt/2008-02-29/\">" +
            "<xmp:CreatorTool>Locus</xmp:CreatorTool><Iptc4xmpExt:DigitalSourceType>$sourceType</Iptc4xmpExt:DigitalSourceType>" +
            "</rdf:Description></rdf:RDF></x:xmpmeta>\n<?xpacket end=\"r\"?>"

    /** [png], a picture of what an AI wrote, with the packet in an `iTXt` chunk right after its header chunk. */
    fun png(png: ByteArray): ByteArray {
        if (png.size <= PNG_HEADER || text(png, 0, PNG_START.length) != PNG_START) return png
        // Keyword, then: not compressed, method 0, no language, no translated keyword.
        val body = "iTXtXML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + packet(AiMarks.IPTC_AI).toByteArray()
        val crc = CRC32().apply { update(body) }.value.toInt()
        return ByteBuffer.allocate(png.size + body.size + 2 * Int.SIZE_BYTES)
            .put(png, 0, PNG_HEADER)
            .putInt(body.size - PNG_TYPE).put(body).putInt(crc)
            .put(png, PNG_HEADER, png.size - PNG_HEADER)
            .array()
    }

    /**
     * [pdf], a chat, with the packet as its document's metadata stream. Android's PdfDocument can't write one, so it is
     * appended as an incremental update: the bytes there stay, and the packet, the catalog that now names it and a cross-
     * reference section for the two follow. Reads only what Android writes (a plain cross-reference table, once).
     */
    fun pdf(pdf: ByteArray): ByteArray {
        val end = pdfEnd(pdf) ?: return pdf
        val packet = packet(IPTC_MIX).toByteArray()
        val out = ByteArrayOutputStream(pdf.size + packet.size + 1024)
        fun write(text: String) = out.write(text.toByteArray(Charsets.ISO_8859_1))
        out.write(pdf)
        write("\n")
        val packetAt = out.size()
        write("${end.size} 0 obj\n<</Type /Metadata /Subtype /XML /Length ${packet.size}>>\nstream\n")
        out.write(packet)
        write("\nendstream\nendobj\n")
        val catalogAt = out.size()
        write("${end.root} 0 obj\n<</Metadata ${end.size} 0 R\n${end.catalog}\nendobj\n")
        val tableAt = out.size()
        write("xref\n${end.root} 1\n${entry(catalogAt)}${end.size} 1\n${entry(packetAt)}")
        write("trailer\n<<${end.trailer.replace(SIZE, "/Size ${end.size + 1}")}\n/Prev ${end.table}>>\nstartxref\n$tableAt\n%%EOF\n")
        return out.toByteArray()
    }

    /**
     * What a PDF's end says: the [trailer]'s entries, where its [table] is, its [size] (the first free object number),
     * and its [root] object with that [catalog]'s text after `<<`.
     */
    private class PdfEnd(val trailer: String, val table: Int, val size: Int, val root: Int, val catalog: String)

    private fun pdfEnd(pdf: ByteArray): PdfEnd? {
        val from = maxOf(0, pdf.size - TAIL)
        val tail = TRAILER.find(String(pdf, from, pdf.size - from, Charsets.ISO_8859_1))
        val trailer = tail?.groupValues?.get(1).orEmpty()
        val table = tail?.groupValues?.get(2)?.toIntOrNull()
        val size = SIZE.find(trailer)?.groupValues?.get(1)?.toIntOrNull()
        val root = ROOT.find(trailer)?.groupValues?.get(1)?.toIntOrNull()
        if (table == null || size == null || root == null) return null
        return catalog(pdf, table, size, root)?.let { PdfEnd(trailer, table, size, root, it) }
    }

    /** The text of object [root], found through the table at [table], after its opening `<<`; null unless it is a catalog without metadata. */
    private fun catalog(pdf: ByteArray, table: Int, size: Int, root: Int): String? {
        val head = "xref\n0 $size\n"
        val at = text(pdf, table + head.length + root * ENTRY, OFFSET_DIGITS).toIntOrNull()
        val start = "$root 0 obj\n<<"
        val fits = root in 1 until size && at != null && text(pdf, table, head.length) == head && text(pdf, at, start.length) == start
        val body = if (fits) text(pdf, at!! + start.length, MAX_CATALOG) else ""
        return body.substringBefore("\nendobj", "").takeIf { "/Type /Catalog" in it && "/Metadata" !in it }
    }

    /** Up to [length] bytes of [bytes] from [at] as text; empty outside the file. */
    private fun text(bytes: ByteArray, at: Int, length: Int): String =
        if (at !in bytes.indices) "" else String(bytes, at, minOf(length, bytes.size - at), Charsets.ISO_8859_1)

    /** A 20-byte cross-reference entry. */
    private fun entry(at: Int) = at.toString().padStart(OFFSET_DIGITS, '0') + " 00000 n \n"

    /** The signature, then the IHDR chunk's length (always 13) and type: how every PNG starts. */
    private const val PNG_START = "\u0089PNG\r\n\u001a\n\u0000\u0000\u0000\rIHDR"

    /** Up to the end of the IHDR chunk: [PNG_START], its 13 bytes and its checksum. */
    private const val PNG_HEADER = 16 + 13 + 4

    /** The bytes of a chunk's type, which its length leaves out. */
    private const val PNG_TYPE = 4
    private const val ENTRY = 20
    private const val OFFSET_DIGITS = 10
    private const val TAIL = 1024
    private const val MAX_CATALOG = 4096
    // Not one that was updated before or is encrypted.
    private val TRAILER = Regex("trailer\\s*<<((?:(?!/Prev|/Encrypt)[^\\x00])*?)>>\\s*startxref\\s+(\\d{1,10})\\s+%%EOF\\s*$")
    private val SIZE = Regex("/Size (\\d{1,9})")
    private val ROOT = Regex("/Root (\\d{1,9}) 0 R")
}
