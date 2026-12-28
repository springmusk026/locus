package dev.locus.core.agent.publish

import java.io.ByteArrayOutputStream

/**
 * The AI mark (docs/design/ai-marks.md) in a picture a model made, a PNG or JPEG as its provider sent it. A file that
 * already says so stays byte for byte: one with a C2PA manifest, whose signature covers the file and would break, or
 * with a `DigitalSourceType` of its own. Any other XMP in it gives way to Locus's packet, as a file holds only one.
 * A file of a shape this doesn't know comes back as it was.
 */
object AiPictureMark {
    fun mark(picture: ByteArray): ByteArray {
        val parts = png(picture) ?: jpeg(picture)
        return if (parts == null || parts.any { it.saysItself }) picture else written(picture, parts)
    }

    /** One chunk or segment of [file], [from] up to [until]. */
    private class Piece(val from: Int, val until: Int, val xmp: Boolean = false, val saysItself: Boolean = false)

    private fun written(file: ByteArray, parts: List<Piece>): ByteArray {
        val isPng = file[0] == PNG_FIRST
        val out = ByteArrayOutputStream(file.size + ROOM)
        parts.filterNot { it.xmp }.forEachIndexed { i, p ->
            out.write(file, p.from, p.until - p.from)
            if (i == 0 && !isPng) out.write(segment())
        }
        return out.toByteArray().let { if (isPng) AiXmp.png(it) else it }
    }

    /** The signature with the header chunk, then every chunk; null when [file] isn't a PNG or its chunks don't add up. */
    private fun png(file: ByteArray): List<Piece>? {
        if (!file.has(0, PNG_SIGNATURE)) return null
        val pieces = mutableListOf(Piece(0, PNG_SIGNATURE.length))
        var at = PNG_SIGNATURE.length
        while (at < file.size) {
            val length = file.int(at) ?: return null
            val end = at.toLong() + length + PNG_CHUNK_FRAME
            if (length < 0 || end > file.size) return null
            val xmp = file.has(at + 4, "iTXt$PNG_XMP")
            pieces += Piece(at, end.toInt(), xmp, saysItself = file.has(at + 4, "caBX") || xmp && file.names(at, end.toInt()))
            at = end.toInt()
        }
        return pieces
    }

    /** The start (with a JFIF or Exif header, which readers want first), each header segment, then the rest as one piece. */
    private fun jpeg(file: ByteArray): List<Piece>? {
        if (!file.has(0, "\u00ff\u00d8\u00ff")) return null
        val pieces = mutableListOf<Piece>()
        var at = 2
        while (true) {
            val marker = file.getOrNull(at + 1)?.toInt()?.and(BYTE)
            if (file.getOrNull(at)?.toInt()?.and(BYTE) != BYTE || marker == null) return null
            // Everything before the picture itself is in the application segments and comments.
            if (marker !in APP0..APP15 && marker != COMMENT) break
            val length = file.short(at + 2) ?: return null
            val end = at + 2 + length
            if (length < 2 || end > file.size) return null
            val xmp = marker == APP1 && file.has(at + 4, JPEG_XMP)
            val c2pa = marker == APP11
            pieces += Piece(at, end, xmp, saysItself = c2pa || xmp && file.names(at, end))
            at = end
        }
        val leads = pieces.firstOrNull()?.takeIf { file.has(it.from + 4, "JFIF") || file.has(it.from + 4, "Exif") }
        val head = Piece(0, leads?.until ?: 2)
        return listOf(head) + pieces.drop(if (leads == null) 0 else 1) + Piece(at, file.size)
    }

    /** Locus's packet as an APP1 segment (XMP specification part 3, "JPEG"). */
    private fun segment(): ByteArray {
        val body = JPEG_XMP.toByteArray(Charsets.ISO_8859_1) + AiXmp.packet(AiMarks.IPTC_AI).toByteArray()
        val length = body.size + 2
        return byteArrayOf(BYTE.toByte(), APP1.toByte(), (length shr 8).toByte(), length.toByte()) + body
    }

    private fun ByteArray.names(from: Int, until: Int) = "DigitalSourceType" in String(this, from, until - from, Charsets.ISO_8859_1)

    private fun ByteArray.has(at: Int, text: String) = size >= at + text.length && text.indices.all { this[at + it] == text[it].code.toByte() }

    private fun ByteArray.short(at: Int): Int? = if (at + 1 < size) (this[at].toInt() and BYTE shl 8) or (this[at + 1].toInt() and BYTE) else null

    private fun ByteArray.int(at: Int): Int? = short(at)?.let { high -> short(at + 2)?.let { (high shl 16) or it } }

    private const val PNG_SIGNATURE = "\u0089PNG\r\n\u001a\n"
    private const val PNG_FIRST = 0x89.toByte()
    private const val PNG_XMP = "XML:com.adobe.xmp\u0000"
    private const val JPEG_XMP = "http://ns.adobe.com/xap/1.0/\u0000"

    /** A chunk's length, type and checksum. */
    private const val PNG_CHUNK_FRAME = 12
    private const val BYTE = 0xFF
    private const val APP0 = 0xE0
    private const val APP1 = 0xE1

    /** JUMBF, where a C2PA manifest is in a JPEG. */
    private const val APP11 = 0xEB
    private const val APP15 = 0xEF
    private const val COMMENT = 0xFE
    private const val ROOM = 1024
}
