package dev.locus.core.linux

import java.io.File
import java.io.InputStream
import java.nio.file.Files

/**
 * Minimal ustar/GNU tar extractor: enough for distro rootfs archives. Keeps permissions and
 * symlinks; turns hard links into copies (Android forbids hard links in app storage).
 *
 * It never writes outside [extract]'s destination ([TarPaths]), never holds more than
 * [MAX_METADATA] bytes of a long-name record in memory, and stops with a [TarException] at the first
 * sign the archive is cut short, rather than leaving a partial system that looks finished
 * (docs/design/linux-setup.md, "Unpacking").
 */
internal class Tar private constructor(
    input: InputStream,
    private val root: File,
    private val fs: TarFs,
    private val checkCancelled: () -> Unit,
) {
    private val stream = TarStream(input, checkCancelled)
    private val header = ByteArray(TarStream.BLOCK)
    private var longName: String? = null
    private var longLink: String? = null
    /** Hard links (name, what it copies), made once every file is there. */
    private val hardLinks = mutableListOf<Pair<String, String>>()

    private fun run() {
        while (stream.readBlock(header) && header.any { it != 0.toByte() }) {
            checkCancelled()
            entry()
        }
        hardLinks.forEach { (name, linkName) ->
            checkCancelled()
            hardLink(name, linkName)
        }
    }

    private fun entry() {
        val size = number(SIZE_AT, SIZE_LEN)
        val type = header[TYPE_AT].toInt().toChar()
        if (type == 'L' || type == 'K') {
            // A GNU long name or long link for the next entry (both can come, in either order).
            val value = metadata(size)
            if (type == 'L') longName = value else longLink = value
            return
        }
        val name = longName ?: ustarName()
        val link = longLink ?: string(LINK_AT, NAME_LEN)
        longName = null
        longLink = null
        val mode = number(MODE_AT, MODE_LEN).toInt() and TarFs.PERMISSION_BITS
        val target = target(name, folder = type == '5')
        if (target == null) {
            stream.skip(size)
            return
        }
        when (type) {
            '0', '\u0000', '7' -> file(target, mode, size)
            '5' -> directory(target, mode, size)
            '2' -> {
                if (TarPaths.linkStaysInside(name, link)) symlink(target, link)
                stream.skip(size)
            }
            '1' -> {
                // Checked again when it's made: links unpacked after this entry can change where it goes.
                hardLinks += name to link
                stream.skip(size)
            }
            else -> stream.skip(size)
        }
    }

    /**
     * Where entry [name] goes. Entries that would land outside the destination are refused (null):
     * skipped, never written. So is anything but a [folder] at the destination itself.
     */
    private fun target(name: String, folder: Boolean): File? {
        if (name.isEmpty()) throw TarException("The archive has an entry with no name.")
        return TarPaths.inside(root, name)?.takeIf { it != root || folder }
    }

    /** The name in the header itself: ustar's prefix field, then the name field. */
    private fun ustarName(): String {
        val prefix = string(PREFIX_AT, PREFIX_LEN)
        return (if (prefix.isNotEmpty()) "$prefix/" else "") + string(0, NAME_LEN)
    }

    private fun file(target: File, mode: Int, size: Long) {
        target.parentFile?.mkdirs()
        target.delete()
        target.outputStream().use { out -> stream.copy(out, size) }
        stream.skipPadding(size)
        runCatching { fs.chmod(target.path, mode) }
    }

    /** A folder; a link at its name is replaced, never followed (chmod would change what it points at). */
    private fun directory(target: File, mode: Int, size: Long) {
        if (Files.isSymbolicLink(target.toPath())) Files.delete(target.toPath())
        target.mkdirs()
        runCatching { fs.chmod(target.path, mode) }
        stream.skip(size)
    }

    private fun symlink(target: File, link: String) {
        target.parentFile?.mkdirs()
        target.delete()
        runCatching { fs.symlink(link, target.path) }
    }

    /**
     * A hard link becomes a copy of its source, which must be a file inside the destination too. Both
     * are resolved now, with every file and link in place; whatever is at the name (a link included,
     * even a dangling one) is removed first, and the copy never replaces or follows anything.
     */
    private fun hardLink(name: String, linkName: String) {
        val file = TarPaths.inside(root, name)?.takeIf { it != root } ?: return
        val source = TarPaths.source(root, linkName)?.takeIf { it != file } ?: return
        file.parentFile?.mkdirs()
        Files.deleteIfExists(file.toPath())
        Files.copy(source.toPath(), file.toPath())
        fs.mode(source.path)?.let { runCatching { fs.chmod(file.path, it) } }
    }

    /** A long-name record's text; refused above [MAX_METADATA], so a forged size can't exhaust memory. */
    private fun metadata(size: Long): String {
        if (size > MAX_METADATA) throw TarException("A long name in the archive claims $size bytes (at most $MAX_METADATA are allowed).")
        val data = ByteArray(size.toInt())
        stream.readFully(data, data.size, "a long name")
        stream.skipPadding(size)
        return String(data, Charsets.UTF_8).trimEnd('\u0000')
    }

    private fun string(offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    /** An octal header field, or GNU's base-256 form (high bit set) used for very large sizes. */
    private fun number(offset: Int, length: Int): Long {
        if (header[offset].toInt() and BASE256_FLAG != 0) {
            var value = (header[offset].toInt() and BASE256_FLAG.inv() and BYTE_MASK).toLong()
            for (i in offset + 1 until offset + length) {
                if (value > Long.MAX_VALUE shr Byte.SIZE_BITS) throw TarException("A header field in the archive is too large.")
                value = (value shl Byte.SIZE_BITS) or (header[i].toLong() and BYTE_MASK.toLong())
            }
            return value
        }
        val text = string(offset, length).trim()
        return if (text.isEmpty()) 0 else text.toLongOrNull(OCTAL) ?: throw TarException("The archive has a damaged header (\"$text\" isn't a number).")
    }

    companion object {
        /** The most a GNU long name or long link may be: far above PATH_MAX (4096). */
        const val MAX_METADATA = 64 * 1024
        private const val NAME_LEN = 100
        private const val MODE_AT = 100
        private const val MODE_LEN = 8
        private const val SIZE_AT = 124
        private const val SIZE_LEN = 12
        private const val TYPE_AT = 156
        private const val LINK_AT = 157
        private const val PREFIX_AT = 345
        private const val PREFIX_LEN = 155
        private const val OCTAL = 8
        private const val BASE256_FLAG = 0x80
        private const val BYTE_MASK = 0xff

        /**
         * Unpacks [input] into [dest]. [checkCancelled] runs before every entry and every 64 KiB read,
         * written or skipped, and stops the work by throwing (a cancelled coroutine's `ensureActive`).
         */
        fun extract(input: InputStream, dest: File, fs: TarFs = TarFs.Android, checkCancelled: () -> Unit = {}) =
            Tar(input, dest.canonicalFile, fs, checkCancelled).run()
    }
}
