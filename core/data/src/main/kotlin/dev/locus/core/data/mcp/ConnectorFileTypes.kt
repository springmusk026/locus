package dev.locus.core.data.mcp

import dev.locus.core.agent.tools.ImageFiles
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * What a file an MCP server returned really is, from its bytes alone (docs/design/mcp-connectors.md, "Files and
 * links in replies"); the server's `mimeType` and the name's extension are never believed. [mimeType] is what
 * Open, Share and Save hand other apps; [type] is the plain name the model and the step row show; [extensions] are
 * the ones a name may keep for it (null: any text extension in [TEXT_EXTENSIONS]); [extension] is put in place of
 * one that claims something else.
 */
class ConnectorFileType(val mimeType: String, val type: String, val extension: String, val extensions: Set<String>?)

object ConnectorFileTypes {
    /** HTML and SVG are kept as text files ("page.html.txt"), so no viewer of Locus's or another app's renders them. */
    val HTML = ConnectorFileType("text/plain", "HTML (kept as text)", "html.txt", setOf("txt"))
    val SVG = ConnectorFileType("text/plain", "SVG (kept as text)", "svg.txt", setOf("txt"))
    val TEXT = ConnectorFileType("text/plain", "Text", "txt", null)
    val UNKNOWN = ConnectorFileType("application/octet-stream", "Unknown type", "bin", OPAQUE)

    /** [bytes]' type: a common format by its signature, UTF-8 text, or [UNKNOWN]. */
    fun of(bytes: ByteArray): ConnectorFileType =
        ImageFiles.sniff(bytes.copyOf(minOf(bytes.size, ImageFiles.HEAD_BYTES)))?.let(PICTURES::getValue)
            ?: SIGNATURES.firstOrNull { (matches, _) -> matches(bytes) }?.second?.let { if (it === ZIP) zipKind(bytes) else it }
            ?: text(bytes)
            ?: UNKNOWN

    /** Whether [bytes] hold [text]'s characters (each one byte) at [offset]. */
    private fun has(bytes: ByteArray, offset: Int, text: String) =
        bytes.size >= offset + text.length && text.indices.all { bytes[offset + it] == text[it].code.toByte() }

    private val ZIP = ConnectorFileType("application/zip", "Zip archive", "zip", setOf("zip", "jar"))

    /** Signatures in the order they're tried; a zip is then looked into ([zipKind]). */
    private val SIGNATURES: List<Pair<(ByteArray) -> Boolean, ConnectorFileType>> by lazy {
        listOf(
            { b: ByteArray -> has(b, 0, "%PDF-") } to type("application/pdf", "PDF", "pdf"),
            { b: ByteArray -> has(b, 0, "\u001F\u008B") } to type("application/gzip", "Gzip archive", "gz", "tgz"),
            { b: ByteArray -> has(b, 0, "PK\u0003\u0004") || has(b, 0, "PK\u0005\u0006") } to ZIP,
            { b: ByteArray -> has(b, 0, "ID3") || MP3_SYNC.any { has(b, 0, it) } } to type("audio/mpeg", "MP3 audio", "mp3"),
            { b: ByteArray -> has(b, 0, "RIFF") && has(b, RIFF_FORM, "WAVE") } to type("audio/wav", "WAV audio", "wav"),
            { b: ByteArray -> has(b, 0, "OggS") } to type("audio/ogg", "Ogg audio", "ogg", "oga", "opus"),
            { b: ByteArray -> has(b, FTYP, "ftyp") && (has(b, BRAND, "M4A ") || has(b, BRAND, "M4B ")) } to type("audio/mp4", "MP4 audio", "m4a"),
            { b: ByteArray -> has(b, FTYP, "ftyp") } to type("video/mp4", "MP4 video", "mp4", "m4v"),
        )
    }

    /**
     * [name] with an extension that fits [kind]: kept when it does, otherwise replaced ("report.pdf" that is HTML
     * becomes "report.html.txt", an APK called "report.pdf" becomes "report.apk").
     */
    fun fitted(name: String, kind: ConnectorFileType): String {
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0) name.substring(dot + 1).lowercase() else ""
        val allowed = kind.extensions ?: TEXT_EXTENSIONS
        val fits = if (kind.extensions == null) ext.isEmpty() || ext in allowed else ext in allowed
        return if (fits) name else (if (dot > 0) name.substring(0, dot) else name) + "." + kind.extension
    }

    private fun type(mime: String, label: String, vararg extensions: String) = ConnectorFileType(mime, label, extensions.first(), extensions.toSet())

    /**
     * A zip, and the formats inside one, by the names of its entries (read from the local headers, nothing
     * inflated): an Android app, an Office or OpenDocument file, an EPUB, else a plain zip.
     */
    private fun zipKind(bytes: ByteArray): ConnectorFileType {
        val names = zipEntries(bytes)
        val first = names.firstOrNull()
        val text = if (first == "mimetype") String(bytes, ZIP_HEADER + first.length, minOf(MIMETYPE_MAX, bytes.size - ZIP_HEADER - first.length).coerceAtLeast(0), Charsets.US_ASCII) else ""
        return when {
            names.any { it == "AndroidManifest.xml" || it == "classes.dex" } -> type("application/vnd.android.package-archive", "Android app (APK)", "apk")
            names.any { it.startsWith("word/") } -> type("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "Word document", "docx")
            names.any { it.startsWith("xl/") } -> type("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "Excel workbook", "xlsx")
            names.any { it.startsWith("ppt/") } -> type("application/vnd.openxmlformats-officedocument.presentationml.presentation", "PowerPoint presentation", "pptx")
            text.startsWith("application/epub+zip") -> type("application/epub+zip", "EPUB book", "epub")
            text.startsWith("application/vnd.oasis.opendocument.text") -> type("application/vnd.oasis.opendocument.text", "OpenDocument text", "odt")
            text.startsWith("application/vnd.oasis.opendocument.spreadsheet") -> type("application/vnd.oasis.opendocument.spreadsheet", "OpenDocument spreadsheet", "ods")
            text.startsWith("application/vnd.oasis.opendocument.presentation") -> type("application/vnd.oasis.opendocument.presentation", "OpenDocument presentation", "odp")
            else -> ZIP
        }
    }

    /** The entry names of a zip's local file headers, in order, at most [MAX_ENTRIES]. */
    private fun zipEntries(bytes: ByteArray): List<String> {
        val names = ArrayList<String>()
        val buffer = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var at: Int? = 0
        while (at != null && names.size < MAX_ENTRIES) at = nextEntry(bytes, buffer, at, names)
        return names
    }

    /** Reads the entry at [at] into [names]; where the next one starts, or null when there's none to read. */
    private fun nextEntry(bytes: ByteArray, buffer: ByteBuffer, at: Int, names: MutableList<String>): Int? {
        if (at + ZIP_HEADER > bytes.size || buffer.getInt(at) != LOCAL_HEADER) return null
        val compressed = buffer.getInt(at + COMPRESSED_AT).toLong() and UINT_MASK
        val nameLength = buffer.getShort(at + NAME_LENGTH_AT).toInt() and USHORT_MASK
        val extraLength = buffer.getShort(at + EXTRA_LENGTH_AT).toInt() and USHORT_MASK
        val fits = at + ZIP_HEADER + nameLength <= bytes.size
        if (fits) names += String(bytes, at + ZIP_HEADER, nameLength, Charsets.UTF_8)
        // A size left for a trailing descriptor (bit 3) can't be walked past: what was read is all there is.
        val sized = buffer.getShort(at + FLAGS_AT).toInt() and DATA_DESCRIPTOR == 0
        val next = at.toLong() + ZIP_HEADER + nameLength + extraLength + compressed
        return next.toInt().takeIf { fits && sized && next <= bytes.size }
    }

    /** UTF-8 text without NUL bytes, and whether it's HTML or SVG; null when it isn't text. */
    private fun text(bytes: ByteArray): ConnectorFileType? {
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = bytes.takeIf { b -> b.none { it == 0.toByte() } }?.let { b -> runCatching { decoder.decode(ByteBuffer.wrap(b)).toString() }.getOrNull() }
        val head = text?.take(MARKUP_HEAD)?.removePrefix("\uFEFF")?.trimStart()?.lowercase()
        return when {
            head == null -> null
            head.startsWith("<svg") || (head.startsWith("<?xml") && "<svg" in head) -> SVG
            HTML_STARTS.any { head.startsWith(it) } || "<script" in head || "<html" in head -> HTML
            else -> TEXT
        }
    }

    private val PICTURES = mapOf(
        "image/png" to type("image/png", "PNG picture", "png"),
        "image/jpeg" to type("image/jpeg", "JPEG picture", "jpg", "jpeg"),
        "image/gif" to type("image/gif", "GIF picture", "gif"),
        "image/webp" to type("image/webp", "WebP picture", "webp"),
        "image/bmp" to type("image/bmp", "BMP picture", "bmp"),
        "image/heif" to type("image/heif", "HEIF picture", "heic", "heif"),
        "image/avif" to type("image/avif", "AVIF picture", "avif"),
    )

    /**
     * Extensions plain text keeps: text, data and source files. Anything else (".pdf", ".html", ".apk") becomes ".txt".
     * Not ".xml": the workspace's documents provider types files by extension (`MimeTypeMap`), and `text/xml` can carry
     * XHTML or a stylesheet a browser runs. None of these maps to HTML, SVG, XML or another type a browser renders.
     */
    val TEXT_EXTENSIONS = setOf(
        "txt", "text", "md", "markdown", "csv", "tsv", "json", "jsonl", "ndjson", "yaml", "yml", "toml", "ini", "cfg", "conf", "log",
        "kt", "kts", "java", "py", "js", "mjs", "ts", "sh", "bash", "zsh", "c", "h", "cpp", "hpp", "cs", "rs", "go", "rb", "php", "swift",
        "dart", "pl", "sql", "css", "tex", "srt", "vtt", "diff", "patch", "properties", "gradle", "r", "lua", "ics", "vcf",
    )

    /** Extensions an unrecognised file keeps: formats with no signature checked here. One Locus checks (".pdf", ".zip") becomes ".bin". */
    private val OPAQUE: Set<String>
        get() = setOf("bin", "dat", "exe", "msi", "dll", "so", "db", "sqlite", "tar", "7z", "rar", "xz", "bz2", "zst", "iso", "dmg", "class", "dex", "ttf", "otf", "woff", "woff2", "tif", "tiff", "psd")

    private val HTML_STARTS = listOf("<!doctype html", "<html", "<head", "<body", "<script", "<iframe")
    /** An MPEG audio frame's first two bytes, for the common layer III versions. */
    private val MP3_SYNC = listOf("\u00FF\u00FB", "\u00FF\u00F3", "\u00FF\u00F2", "\u00FF\u00FA")
    private const val RIFF_FORM = 8
    private const val FTYP = 4
    private const val BRAND = 8
    private const val LOCAL_HEADER = 0x04034B50
    private const val ZIP_HEADER = 30
    private const val FLAGS_AT = 6
    private const val COMPRESSED_AT = 18
    private const val NAME_LENGTH_AT = 26
    private const val EXTRA_LENGTH_AT = 28
    private const val UINT_MASK = 0xFFFFFFFFL
    private const val USHORT_MASK = 0xFFFF
    private const val DATA_DESCRIPTOR = 0x8
    private const val MIMETYPE_MAX = 64
    private const val MAX_ENTRIES = 2_000
    private const val MARKUP_HEAD = 4_096
}
