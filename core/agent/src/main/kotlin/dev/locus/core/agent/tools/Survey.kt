package dev.locus.core.agent.tools

import dev.locus.core.agent.ToolException
import dev.locus.core.model.FileTrees
import java.io.File
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * What was at one place and below it at one moment: each item's kind, size and modified time, by its path below the
 * place ("" is the place itself). Two that are equal say nothing changed in between, as far as the storage tells.
 */
internal data class Survey(val items: Map<String, Item>) {
    /** [size] and [modified] are 0 for a folder, and where a storage app doesn't say. */
    data class Item(val isDirectory: Boolean, val size: Long = 0, val modified: Long = 0) {
        constructor(e: DocEntry) : this(e.isDirectory, if (e.isDirectory) 0 else e.size.coerceAtLeast(0), if (e.isDirectory) 0 else e.modified)
    }

    /** Throws when [now], taken after a copy of [shown], isn't this one: a file that came or changed meanwhile isn't in the copy. */
    fun requireSame(now: Survey, shown: String) {
        if (now != this) throw ToolException("'$shown' changed while it was copied, so Locus didn't remove or replace it. Try again.")
    }

    /**
     * Whether [kept] is a whole copy of this: everything here is in it, with its size. Only a file whose size the
     * storage app doesn't say is read again, with [open], to compare its bytes.
     */
    fun isIn(kept: File, open: (String) -> InputStream): Boolean = items.all { (path, item) ->
        val copy = if (path.isEmpty()) kept else File(kept, path)
        when {
            item.isDirectory -> copy.isDirectory
            !copy.isFile -> false
            item.size > 0 -> copy.length() == item.size
            else -> FailedWrites.same(open(path), copy.inputStream())
        }
    }

    companion object {
        /** The file at [file] itself now, never what a link there leads to; null when nothing is. */
        fun item(file: File): Item? = runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()?.let(::item)

        private fun item(a: BasicFileAttributes) = if (a.isDirectory) Item(true) else Item(false, a.size(), a.lastModifiedTime().toMillis())

        /** [root] on disk, links counted as links. */
        fun of(root: File): Survey {
            val items = HashMap<String, Item>()
            val top = root.toPath()
            if (!FileTrees.exists(root)) return Survey(items)
            Files.walkFileTree(top, object : SimpleFileVisitor<Path>() {
                private fun add(path: Path, a: BasicFileAttributes): FileVisitResult {
                    items[top.relativize(path).toString()] = item(a)
                    return FileVisitResult.CONTINUE
                }

                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) = add(dir, attrs)
                override fun visitFile(file: Path, attrs: BasicFileAttributes) = add(file, attrs)
            })
            return Survey(items)
        }
    }
}
