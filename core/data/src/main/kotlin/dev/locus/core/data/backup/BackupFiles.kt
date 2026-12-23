package dev.locus.core.data.backup

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/** Files were moved, deleted or rewritten while a backup read them, so it wouldn't be whole. Backing up again can work. */
class BackupFilesChangedException(message: String) : IOException(message)

/** The files a backup reads: listed for the plan, then opened one by one. None is left out without an error (#855). */
internal object BackupFiles {
    /** [unreadable] gets a folder that can't be listed; by default that fails, since what is in it would be left out. */
    fun tree(
        dir: File,
        prefix: String,
        unreadable: (path: String) -> Unit = { throw IOException("Locus can't read the folder $it, so it can't be backed up") },
        skip: (File) -> Boolean = { false },
    ): List<BackupArchive.Item> {
        if (!dir.isDirectory) return emptyList()
        val out = mutableListOf<BackupArchive.Item>()
        fun walk(d: File, path: String) {
            val listed = d.listFiles()
            if (listed == null) {
                if (d.isDirectory) unreadable(path) else throw changed(path)
            }
            val children = listed.orEmpty().sortedBy { it.name }
            if (children.isEmpty() && path != prefix) out += BackupArchive.Item("$path/", null, 0)
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue // Never follow a link out of the folder.
                val childPath = "$path/${child.name}"
                when {
                    child.isDirectory -> walk(child, childPath)
                    child.isFile -> if (!skip(child)) out += BackupArchive.Item(childPath, child, child.length())
                }
            }
        }
        walk(dir, prefix)
        return out
    }

    fun changed(entry: String) = BackupFilesChangedException("A file changed while it was backed up: $entry")

    /** [item]'s file, open; a file that is gone (moved or deleted since the plan) never becomes an empty one in the backup. */
    fun open(item: BackupArchive.Item): InputStream = try {
        checkNotNull(item.file).inputStream()
    } catch (e: IOException) {
        throw if (item.file?.isFile == true) e else changed(item.entry)
    }
}
