package dev.locus.core.data.export

import java.io.File
import java.nio.file.Files

/** The folder name for chat [chatId] under cache/exports: its id with every character outside `[A-Za-z0-9_-]` replaced by `_`. */
internal fun chatFolderName(chatId: String): String = chatId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifEmpty { "_" }

/**
 * Deletes the files under [dir], subfolders included, last modified before [cutoff], then the subfolders left empty
 * that are older than [cutoff] too, so a chat's folder just made for a new copy isn't taken before the copy is
 * written ([dir] itself stays). A link is never followed, only deleted itself (nothing of Locus's makes one).
 */
internal fun sweepOlderThan(dir: File, cutoff: Long) {
    for (child in dir.listFiles().orEmpty()) {
        when {
            Files.isSymbolicLink(child.toPath()) -> child.delete()
            child.isDirectory -> {
                // Its time before the sweep: the last copy written into it, not the deletes below.
                val written = child.lastModified()
                sweepOlderThan(child, cutoff)
                if (written < cutoff && child.list().isNullOrEmpty()) child.delete()
            }
            child.lastModified() < cutoff -> child.delete()
        }
    }
}

/** Deletes everything under [dir] ([dir] itself stays), never following a link. */
internal fun wipe(dir: File) {
    for (child in dir.listFiles().orEmpty()) {
        if (child.isDirectory && !Files.isSymbolicLink(child.toPath())) wipe(child)
        child.delete()
    }
}
