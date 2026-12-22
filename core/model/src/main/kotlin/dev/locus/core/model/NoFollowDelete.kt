package dev.locus.core.model

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView

/**
 * Deletes a tree inside a folder Linux can write (`/workspace`) without ever leaving it, even when a running Linux
 * program swaps a folder on the way for a link at that moment. [FileTrees.delete] can't promise that: it checks paths,
 * then deletes by path. This works relative to open folders instead (`SecureDirectoryStream`: `openat` with
 * `O_NOFOLLOW`, `fstatat`, `unlinkat`), starting from a folder of Locus's own that Linux can't name, so a folder
 * swapped for a link can't be entered: opening it fails, and the delete stops there. A link inside the tree is
 * removed itself, never followed.
 *
 * Where the platform's folders don't support it (the stream isn't a [SecureDirectoryStream]), nothing is deleted.
 */
object NoFollowDelete {
    /** Folders deeper than this aren't entered; the delete stops instead. */
    private const val MAX_DEPTH = 64

    /**
     * Deletes [parts] (one folder name each, nothing like `..`) below [anchor], everything in it included. True when it's
     * gone or was never there; false when it couldn't be deleted safely (a link on the way, a folder that changed while
     * it was being emptied, or no `SecureDirectoryStream`), in which case part of it may be left.
     */
    fun deleteBelow(anchor: File, parts: List<String>): Boolean {
        require(parts.isNotEmpty() && parts.none { it.isEmpty() || it == "." || it == ".." || '/' in it || '\u0000' in it }) { "Not a path below $anchor: $parts" }
        return try {
            Files.newDirectoryStream(anchor.toPath()).use { top -> top is SecureDirectoryStream<Path> && deleteIn(top, parts) }
        } catch (_: NoSuchFileException) {
            true
        } catch (_: IOException) {
            false
        }
    }

    /** [parts] below [dir]: each folder on the way opened without following a link, then the last one deleted. */
    private fun deleteIn(dir: SecureDirectoryStream<Path>, parts: List<String>): Boolean {
        val name = Paths.get(parts.first())
        if (parts.size > 1) return dir.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS).use { deleteIn(it, parts.drop(1)) }
        removeEntry(dir, name, depth = 0)
        return true
    }

    /** Removes [name] in [dir]: a folder after everything in it, anything else (a link included) by itself. */
    private fun removeEntry(dir: SecureDirectoryStream<Path>, name: Path, depth: Int) {
        val attrs = dir.getFileAttributeView(name, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)?.readAttributes()
            ?: throw IOException("Can't tell what $name is")
        if (!attrs.isDirectory) {
            dir.deleteFile(name)
            return
        }
        if (depth >= MAX_DEPTH) throw IOException("$name is too deep")
        dir.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS).use { inner ->
            // Names first: nothing is removed while the folder is being read.
            val children = inner.map { it.fileName }
            children.forEach { removeEntry(inner, it, depth + 1) }
        }
        dir.deleteDirectory(name)
    }
}
