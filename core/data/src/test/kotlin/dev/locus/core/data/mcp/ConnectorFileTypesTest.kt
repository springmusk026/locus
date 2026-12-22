package dev.locus.core.data.mcp

import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals

/** A file's type comes from its bytes, and a name that claims another type is corrected. */
class ConnectorFileTypesTest {
    private fun named(name: String, bytes: ByteArray) = ConnectorFileTypes.of(bytes).let { ConnectorFileTypes.fitted(name, it) to it.mimeType }

    @Test
    fun `common types by their signatures`() {
        assertEquals("application/pdf", ConnectorFileTypes.of(FileBytes.pdf).mimeType)
        assertEquals("image/png", ConnectorFileTypes.of(Pictures.png(2, 2)).mimeType)
        assertEquals("application/gzip", ConnectorFileTypes.of(byteArrayOf(0x1F, 0x8B.toByte(), 8, 0)).mimeType)
        assertEquals("audio/mpeg", ConnectorFileTypes.of("ID3\u0004\u0000".toByteArray()).mimeType)
        assertEquals("audio/wav", ConnectorFileTypes.of("RIFF\u0000\u0000\u0000\u0000WAVEfmt ".toByteArray()).mimeType)
        assertEquals("audio/ogg", ConnectorFileTypes.of("OggS\u0000\u0002".toByteArray()).mimeType)
        assertEquals("video/mp4", ConnectorFileTypes.of("\u0000\u0000\u0000\u0018ftypisom".toByteArray()).mimeType)
        assertEquals("audio/mp4", ConnectorFileTypes.of("\u0000\u0000\u0000\u0018ftypM4A ".toByteArray()).mimeType)
        assertEquals("text/plain", ConnectorFileTypes.of("plain words, ünïcode".toByteArray()).mimeType)
        assertEquals("application/octet-stream", ConnectorFileTypes.of(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0, 1)).mimeType)
        assertEquals("application/octet-stream", ConnectorFileTypes.of(byteArrayOf(0xC3.toByte(), 0x28)).mimeType)
    }

    @Test
    fun `zips and the formats inside them`() {
        assertEquals("application/zip", ConnectorFileTypes.of(FileBytes.zip("a.txt")).mimeType)
        assertEquals("application/vnd.android.package-archive", ConnectorFileTypes.of(FileBytes.zip("AndroidManifest.xml", "classes.dex")).mimeType)
        assertEquals("docx", ConnectorFileTypes.of(FileBytes.zip("[Content_Types].xml", "word/document.xml")).extension)
        assertEquals("xlsx", ConnectorFileTypes.of(FileBytes.zip("[Content_Types].xml", "xl/workbook.xml")).extension)
        assertEquals("pptx", ConnectorFileTypes.of(FileBytes.zip("[Content_Types].xml", "ppt/presentation.xml")).extension)
        assertEquals("odt", ConnectorFileTypes.of(FileBytes.zip("mimetype" to "application/vnd.oasis.opendocument.text")).extension)
        assertEquals("epub", ConnectorFileTypes.of(FileBytes.zip("mimetype" to "application/epub+zip")).extension)
    }

    @Test
    fun `a disguised file gets its real extension`() {
        assertEquals("report.html.txt" to "text/plain", named("report.pdf", "<!DOCTYPE html><script>alert(1)</script>".toByteArray()))
        assertEquals("report.apk" to "application/vnd.android.package-archive", named("report.pdf", FileBytes.zip("AndroidManifest.xml")))
        assertEquals("photo.png" to "image/png", named("photo.jpg", Pictures.png(1, 1)))
        assertEquals("notes.txt" to "text/plain", named("notes.pdf", "hello".toByteArray()))
        assertEquals("tool.bin" to "application/octet-stream", named("tool.pdf", byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0, 1)))
        assertEquals("song.bin" to "application/octet-stream", named("song.mp3", byteArrayOf(0, 1, 2, 3)))
    }

    @Test
    fun `HTML and SVG are kept as text, never as pages`() {
        assertEquals("page.html.txt" to "text/plain", named("page.html", "<html><body>hi</body></html>".toByteArray()))
        assertEquals("logo.svg.txt" to "text/plain", named("logo.svg", "<svg xmlns='http://www.w3.org/2000/svg'><script/></svg>".toByteArray()))
        assertEquals("logo.svg.txt" to "text/plain", named("logo.svg", "<?xml version='1.0'?>\n<svg></svg>".toByteArray()))
        assertEquals("page.txt" to "text/plain", named("page.txt", "<html></html>".toByteArray()))
        // Plain text named as a page is just text.
        assertEquals("x.txt" to "text/plain", named("x.html", "hello".toByteArray()))
    }

    @Test
    fun `a matching name is kept`() {
        assertEquals("a.pdf" to "application/pdf", named("a.pdf", FileBytes.pdf))
        assertEquals("a.jpeg" to "image/jpeg", named("a.jpeg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals("notes.md" to "text/plain", named("notes.md", "# Notes".toByteArray()))
        assertEquals("run.sh" to "text/plain", named("run.sh", "#!/bin/sh\nrm -rf /\n".toByteArray()))
        assertEquals("README" to "text/plain", named("README", "read me".toByteArray()))
        assertEquals("data.sqlite" to "application/octet-stream", named("data.sqlite", byteArrayOf(0, 1, 2)))
    }

    @Test
    fun `XML is never kept as xml, so the documents provider can't call it text-xml`() {
        assertEquals("feed.txt" to "text/plain", named("feed.xml", "<?xml version='1.0'?><rss/>".toByteArray()))
        assertEquals("x.txt" to "text/plain", named("x.xml", "<a/>".toByteArray()))
        kotlin.test.assertFalse("xml" in ConnectorFileTypes.TEXT_EXTENSIONS)
    }
}

/** Small files of known types, for the connector file tests. */
internal object FileBytes {
    val pdf = "%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n".toByteArray()

    fun zip(vararg names: String): ByteArray = zip(*names.map { it to "x" }.toTypedArray())

    /** A zip whose entries are stored (not deflated), as OpenDocument's `mimetype` must be. */
    fun zip(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, text) ->
                val bytes = text.toByteArray()
                val crc = java.util.zip.CRC32().apply { update(bytes) }
                zip.putNextEntry(ZipEntry(name).apply { method = ZipEntry.STORED; size = bytes.size.toLong(); compressedSize = size; this.crc = crc.value })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
