package dev.locus.core.data.repository

import dev.locus.core.agent.tools.Workspace
import dev.locus.core.llm.AttachmentReader
import dev.locus.core.model.NoFollowFiles
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import javax.inject.Inject

/**
 * Reads the files attached to a chat without following a link a Linux program put at the name, or a folder
 * it swapped for one between Locus's check and its open (#597; docs/design/linux-isolation.md, "Closing the
 * read race"). Attachments are Locus's copies in the workspace's `inbox/`, which Linux can write: those are
 * read through [Workspace.read], so only a link that stays inside the workspace is followed. A file kept
 * elsewhere in Locus's own storage (a tool's picture, a page's picture), where Linux can't reach, is opened
 * with `O_NOFOLLOW`, so a link at its own name is still refused.
 *
 * What it reads goes to a model provider (as an [AttachmentReader]), a coding agent, a project's inbox or
 * another app; the copy a refusal stops is a file of Locus's own.
 */
class AttachmentFiles @Inject constructor(private val workspace: Workspace) : AttachmentReader {
    /** [file] read with [block], checked as the class says. Throws when it can't be read or is refused. */
    fun <T> read(file: File, block: (InputStream) -> T): T =
        if (inWorkspace(file)) workspace.read(file, block) else NoFollowFiles.opener.openRead(file.toPath()).use { block(it.input) }

    /** [file] opened as [read] opens it, for a caller that hands the stream on; closing it closes the file. */
    fun open(file: File): InputStream {
        if (inWorkspace(file)) return workspace.open(file)
        val reading = NoFollowFiles.opener.openRead(file.toPath())
        return object : FilterInputStream(reading.input) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    reading.close()
                }
            }
        }
    }

    /** [file]'s bytes, read as [read] does, or null when it is over [max] bytes. Throws when it can't be read or is refused. */
    fun readBytes(file: File, max: Long): ByteArray? = read(file) { AttachmentReader.readAtMost(it, max) }

    /** For a model request: [readBytes], or null for anything that can't be read (the attachment goes as a note). */
    override fun read(file: File, max: Long): ByteArray? = runCatching { readBytes(file, max) }.getOrNull()

    /**
     * Whether [file] is named below the workspace: any folder on its path is the workspace itself, under whatever
     * name (`/data/user/0` or `/data/data`). A folder on the way swapped for a link leading out still counts, so
     * the read is refused rather than taken for one outside.
     */
    private fun inWorkspace(file: File): Boolean =
        generateSequence(file.absoluteFile.parentFile) { it.parentFile }.any { dir -> runCatching { dir.canonicalFile == workspace.base }.getOrDefault(false) }
}
