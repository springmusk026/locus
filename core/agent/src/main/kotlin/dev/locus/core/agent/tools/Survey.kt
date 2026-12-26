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

/** What is at [shown] changed while it was copied, so it was left in place. */
internal class ChangedMeanwhileException(shown: String) : ToolException("'$shown' changed while it was copied, so Locus didn't remove or replace it. Try again.")

/**
 * What was at one place and below it at one moment: each item's kind, size and modified time, by its path below the
 * place ("" is the place itself). Two that are equal say nothing changed in between, as far as the storage tells.
 */
internal data class Survey(val items: Map<String, Item>) {
    /** [size] and [modified] are 0 for a folder, and where a storage app doesn't say. */
    data class Item(val isDirectory: Boolean, val size: Long = 0, val modified: Long = 0) {
        constructor(e: DocEntry) : this(e.isDirectory, if (e.isDirectory) 0 else e.size.coerceAtLeast(0), if (e.isDirectory) 0 else e.modified)
    }

    /** Whether the place is a file: then its bytes can settle what a listing leaves open. */
    val isFile get() = items[""]?.isDirectory == false

    /** Throws when [now], taken after a copy of [shown], isn't this one: a file that came or changed meanwhile isn't in the copy. */
    fun requireSame(now: Survey, shown: String) {
        if (now != this) throw ChangedMeanwhileException(shown)
    }

    /**
     * Whether [kept] is a whole copy of this: everything here is in it, with its size. A file is read again, with
     * [originals], only when its size is another one or isn't listed, or for all with [byBytes]: the listed size can be
     * out of date. A copy shorter than listed can also mean a read that ended early, twice, so it counts only when it
     * is what Locus wrote there last.
     */
    fun isIn(kept: File, originals: Originals, byBytes: Boolean = false): Boolean = items.all { (path, item) ->
        val copy = if (path.isEmpty()) kept else File(kept, path)
        when {
            item.isDirectory -> copy.isDirectory
            !copy.isFile -> false
            item.size > 0 && copy.length() == item.size && !byBytes -> true
            !FailedWrites.same(originals.open(path), copy.inputStream()) -> false
            else -> copy.length() >= item.size || originals.wroteLast(path, copy)
        }
    }

    /** The files a survey lists, by their paths in it. */
    interface Originals {
        fun open(path: String): InputStream

        /** Whether [copy] is what Locus itself last wrote to the file. */
        fun wroteLast(path: String, copy: File): Boolean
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
