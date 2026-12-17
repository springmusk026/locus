package dev.locus.core.linux

import dev.locus.core.model.FileTrees
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * The file operations [SystemCarry] does in a tree Linux can write: nothing is followed through a link,
 * no folder is created through one, and nothing is read past a cap.
 */
object CarryFiles {
    /**
     * The text of `etc/apk/world` in the system at [root], or null when it's missing, too big, or
     * isn't a plain file in plain folders (a link Linux left there could name any file on the phone).
     */
    fun readWorld(root: File): String? {
        val world = File(root, "etc/apk/world")
        val plain = isPlainDir(root) && isPlainDir(File(root, "etc")) && isPlainDir(File(root, "etc/apk")) && isPlainFile(world)
        // Opened without following a link (one swapped in after the look above), and read no further than the cap.
        return if (!plain) {
            null
        } else {
            runCatching {
                Files.newByteChannel(world.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
                    val buf = ByteBuffer.allocate(MAX_WORLD + 1)
                    var n: Int
                    do {
                        n = ch.read(buf)
                    } while (n > 0 && buf.hasRemaining())
                    if (buf.position() > MAX_WORLD) null else String(buf.array(), 0, buf.position(), Charsets.UTF_8)
                }
            }.getOrNull()
        }
    }

    /**
     * True when [root]'s `/root` or `/home` holds anything (or is a link the user made): a system whose
     * home must be carried, never unpacked over.
     */
    fun hasUserData(root: File): Boolean = listOf("root", "home").any { name ->
        val dir = File(root, name)
        FileTrees.isLink(dir) || (isPlainDir(dir) && !dir.list().isNullOrEmpty())
    }

    /** Creates [relative] below [root] folder by folder; null when something on the way is a link or a file. */
    internal fun plainDirs(root: File, relative: String): File? {
        var dir: File? = root.takeIf { isPlainDir(it) }
        for (part in relative.split('/')) {
            val parent = dir ?: break
            val next = File(parent, part)
            if (!FileTrees.exists(next)) next.mkdir()
            dir = next.takeIf { isPlainDir(it) }
        }
        return dir
    }

    /** True when every folder above [relative] in [root] is a plain folder (not a link). */
    internal fun parentsArePlain(root: File, relative: String): Boolean {
        var dir = root
        return relative.split('/').dropLast(1).all { part ->
            dir = File(dir, part)
            isPlainDir(dir)
        }
    }

    /** Renames [from] to [to] without following a link at either; fails rather than copying. */
    internal fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    internal fun isPlainDir(file: File) = attrs(file)?.isDirectory == true

    internal fun isPlainFile(file: File) = attrs(file)?.isRegularFile == true

    private fun attrs(file: File): BasicFileAttributes? =
        runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()

    private const val MAX_WORLD = 256 * 1024
}
