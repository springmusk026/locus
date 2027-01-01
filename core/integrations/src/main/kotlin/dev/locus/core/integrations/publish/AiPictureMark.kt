package dev.locus.core.integrations.publish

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

    /** [first], then the piece [next] finds at the end of the one before it, up to the end of [file]; null when one doesn't add up, or past [MAX_PIECES]. */
    private fun walk(file: ByteArray, first: Piece, next: (Int) -> Piece?): List<Piece>? {
        val pieces = mutableListOf(first)
        while (pieces.last().until < file.size) pieces += (if (pieces.size < MAX_PIECES) next(pieces.last().until) else null) ?: return null
        return pieces
    }

    /** The signature, then every chunk; null when [file] isn't a PNG or its chunks don't add up. */
    private fun png(file: ByteArray): List<Piece>? =
        if (file.has(0, PNG_SIGNATURE)) walk(file, Piece(0, PNG_SIGNATURE.length)) { chunk(file, it) } else null

    private fun chunk(file: ByteArray, at: Int): Piece? {
        val length = file.int(at) ?: -1
        val end = at.toLong() + length + PNG_CHUNK_FRAME
        if (length < 0 || end > file.size) return null
        val xmp = file.has(at + LENGTH_BYTES, "iTXt$PNG_XMP")
        return Piece(at, end.toInt(), xmp, saysItself = file.has(at + LENGTH_BYTES, "caBX") || xmp && file.names(at, end.toInt()))
    }

    /** The start (with a JFIF or Exif header, which readers want first), each header segment, then the rest as one piece. */
    private fun jpeg(file: ByteArray): List<Piece>? {
        if (!file.has(0, "\u00ff\u00d8\u00ff")) return null
        val pieces = walk(file, Piece(0, 2)) { header(file, it) }?.takeIf { !isHeader(file.byte(it.last().from + 1)) }
        val lead = pieces?.get(1)?.takeIf { file.has(it.from + HEADER_BYTES, "JFIF") || file.has(it.from + HEADER_BYTES, "Exif") }
        return if (lead == null) pieces else listOf(Piece(0, lead.until)) + pieces.drop(2)
    }

    /** The header segment at [at], or from the first that isn't one everything up to the end. */
    private fun header(file: ByteArray, at: Int): Piece? {
        val marker = file.byte(at + 1).takeIf { file.byte(at) == BYTE }
        val length = file.short(at + 2) ?: 0
        val end = at + 2 + length
        return when {
            marker == null -> null
            !isHeader(marker) -> Piece(at, file.size)
            length < 2 || end > file.size -> null
            else -> {
                val xmp = marker == APP1 && file.has(at + HEADER_BYTES, JPEG_XMP)
                Piece(at, end, xmp, saysItself = marker == APP11 || xmp && file.names(at, end))
            }
        }
    }

    /** Everything before the picture itself is in the application segments and comments. */
    private fun isHeader(marker: Int?) = marker != null && (marker in APP0..APP15 || marker == COMMENT)

    /** Locus's packet as an APP1 segment (XMP specification part 3, "JPEG"). */
    private fun segment(): ByteArray {
        val body = JPEG_XMP.toByteArray(Charsets.ISO_8859_1) + AiXmp.packet(AiMarks.IPTC_AI).toByteArray()
        val length = body.size + 2
        return byteArrayOf(BYTE.toByte(), APP1.toByte(), (length shr BYTE_BITS).toByte(), length.toByte()) + body
    }

    private const val PNG_SIGNATURE = "\u0089PNG\r\n\u001a\n"
    private const val PNG_FIRST = 0x89.toByte()
    private const val PNG_XMP = "XML:com.adobe.xmp\u0000"
    private const val JPEG_XMP = "http://ns.adobe.com/xap/1.0/\u0000"

    /** A chunk's length, type and checksum. */
    private const val PNG_CHUNK_FRAME = 12

    /** Before a chunk's type. */
    private const val LENGTH_BYTES = 4

    /** A segment's marker and length. */
    private const val HEADER_BYTES = 4
    private const val APP0 = 0xE0
    private const val APP1 = 0xE1

    /** JUMBF, where a C2PA manifest is in a JPEG. */
    private const val APP11 = 0xEB
    private const val APP15 = 0xEF
    private const val COMMENT = 0xFE
    private const val ROOM = 1024

    /** Far more pieces than a real picture has; a file of nothing but empty ones would fill the memory with them. */
    private const val MAX_PIECES = 5_000
}

private const val BYTE = 0xFF
private const val BYTE_BITS = 8

private fun ByteArray.names(from: Int, until: Int) = "DigitalSourceType" in String(this, from, until - from, Charsets.ISO_8859_1)

private fun ByteArray.has(at: Int, text: String) = size >= at + text.length && text.indices.all { this[at + it] == text[it].code.toByte() }

private fun ByteArray.byte(at: Int): Int? = getOrNull(at)?.toInt()?.and(BYTE)

private fun ByteArray.short(at: Int): Int? = byte(at)?.let { high -> byte(at + 1)?.let { (high shl BYTE_BITS) or it } }

private fun ByteArray.int(at: Int): Int? = short(at)?.let { high -> short(at + 2)?.let { (high shl 2 * BYTE_BITS) or it } }
