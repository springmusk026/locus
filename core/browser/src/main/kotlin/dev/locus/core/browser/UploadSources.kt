package dev.locus.core.browser

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.SendFile
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.FileTrees
import java.io.File

/**
 * browser_upload's files, read once the user approved them and only through the workspace (#597;
 * docs/design/linux-isolation.md, "Closing the read race"). The tool names the files before the
 * approval, and a Linux program could put a link to Locus's own data at one of those names, or swap a
 * folder for one, in between. A file input gets the bytes read here. The page's file picker gets copies
 * in Locus's cache, which Linux can't reach, so WebView never opens a workspace path itself.
 */
internal class UploadSources(
    private val workspace: Workspace,
    /** Locus's own folder for the picker's copies (in the app's cache). */
    private val cache: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Each of [files] (from [Workspace.existing]) read without following a link, within the upload limit
     * as a whole: a file that grew since it was approved is refused rather than sent cut short.
     */
    fun read(files: List<File>): List<ByteArray> {
        var total = 0L
        return files.map { file ->
            val bytes = workspace.readBytes(file, (Transfers.MAX_UPLOAD_BYTES - total + 1).toInt())
            total += bytes.size
            if (total > Transfers.MAX_UPLOAD_BYTES) {
                throw ToolException("These files are now over the ${SendFile.readableSize(Transfers.MAX_UPLOAD_BYTES)} upload limit.")
            }
            bytes
        }
    }

    /**
     * Copies of [files], read as [read] reads them, for the page's file picker: each under its own name in a new
     * folder of [cache]. Sets older than an hour are removed first (a page reads its files when its form is sent).
     */
    fun copies(files: List<File>): List<File> {
        val now = clock()
        cache.listFiles().orEmpty().filter { now - it.lastModified() > KEEP_MS }.forEach { FileTrees.delete(it) }
        val contents = read(files)
        val set = File(cache, "$now-${(0..0xffff).random().toString(16)}")
        return files.zip(contents).mapIndexed { i, (file, bytes) ->
            File(set, i.toString()).apply { mkdirs() }.resolve(file.name).apply { writeBytes(bytes) }
        }
    }

    private companion object {
        const val KEEP_MS = 60 * 60 * 1000L
    }
}
