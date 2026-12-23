package dev.locus.core.data.backup

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/** Files were moved, deleted or rewritten while a backup read them, so it wouldn't be whole. Backing up again can work. */
class BackupFilesChangedException(message: String) : IOException(message)

/** The files a backup reads: listed for the plan, then opened one by one. None is left out without an error (#855). */
internal object BackupFiles {
    /**
     * Everything under [dir], as entries under [prefix]; links aren't followed. [problem] gets what would be left out or
     * make a backup that can't be restored: by default it is thrown. An estimate ([BackupArchive.sizeOf]) goes on.
     */
    fun tree(
        dir: File,
        prefix: String,
        problem: (IOException) -> Unit = { throw it },
        skip: (File) -> Boolean = { false },
    ): List<BackupArchive.Item> {
        if (!dir.isDirectory) return emptyList()
        val out = mutableListOf<BackupArchive.Item>()
        fun walk(d: File, path: String) {
            val children = children(d, path, problem)
            if (children.isEmpty() && path != prefix) out += BackupArchive.Item("$path/", null, 0)
            for (child in children) {
                val childPath = "$path/${child.name}"
                nameProblem(childPath)?.let(problem)
                when {
                    child.isDirectory -> walk(child, childPath)
                    child.isFile -> if (!skip(child)) out += BackupArchive.Item(childPath, child, child.length())
                    closed(child) -> problem(unreadable(childPath))
                }
            }
        }
        walk(dir, prefix)
        return out
    }

    /** What is in [d], sorted, without links: never follow one out of the folder. */
    private fun children(d: File, path: String, problem: (IOException) -> Unit): List<File> {
        val listed = d.listFiles()
        if (listed == null) problem(if (d.isDirectory) unreadable(path) else changed(path))
        return listed.orEmpty().filterNot { Files.isSymbolicLink(it.toPath()) }.sortedBy { it.name }
    }

    /** A restore refuses the whole backup for some names (one with a backslash), so such a file can't be in it. */
    private fun nameProblem(path: String): IOException? =
        if (BackupArchive.isSafe(path)) null else IOException("A backup can't hold a file with this name: $path")

    /** In a folder that lists its names but doesn't let them be opened (no x permission): it is there, and can't be read. */
    private fun closed(file: File): Boolean = !file.exists() && !Files.notExists(file.toPath())

    private fun unreadable(path: String) = IOException("Locus can't read $path, so it can't be backed up")

    fun changed(entry: String) = BackupFilesChangedException("A file changed while it was backed up: $entry")

    /** [item]'s file, open; a file that is gone (moved or deleted since the plan) never becomes an empty one in the backup. */
    fun open(item: BackupArchive.Item): InputStream = try {
        checkNotNull(item.file).inputStream()
    } catch (e: IOException) {
        throw if (item.file?.isFile == true) e else changed(item.entry)
    }
}
