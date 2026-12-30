package dev.locus.core.browser

import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.FileTrees
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException

/** Where the browser's downloads are saved in the workspace ([Transfers.DOWNLOAD_DIR]). */
internal class DownloadFolder(private val workspace: Workspace) {
    /**
     * Saves a download as [name], or "name (2)" and so on when that is taken. The file is made, empty, before [write]
     * asks for the content, so of downloads running at once (in one chat or in several) each has a name of its own.
     * When [write] fails or is cancelled, that file goes again, and no other. [site], where it comes from, is remembered
     * with it (docs/design/taint.md, "Files from outside").
     */
    suspend fun save(name: String, site: String, write: suspend (File) -> Unit): File {
        val file = reserve(name, FileOrigin.of(FileOrigin.Kind.DOWNLOAD, site))
        try {
            write(file)
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            file.delete()
            throw e
        }
        return file
    }

    private fun reserve(name: String, origin: FileOrigin): File {
        // The folder is made, and the file opened, without following a link (Workspace.write).
        val dir = workspace.resolve(Transfers.DOWNLOAD_DIR)
        repeat(MAX_TRIES) {
            val file = File(dir, Transfers.unique(name) { FileTrees.exists(File(dir, it)) })
            try {
                workspace.write(file, createNew = true, origin = origin) { }
                return file
            } catch (_: FileAlreadyExistsException) {
                // Another download took the name since the look; try the next one.
            }
        }
        throw IOException("no free name for $name")
    }

    private companion object {
        const val MAX_TRIES = 50
    }
}
