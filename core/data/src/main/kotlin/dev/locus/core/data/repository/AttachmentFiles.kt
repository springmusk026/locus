package dev.locus.core.data.repository

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.llm.AttachmentReader
import dev.locus.core.model.NoFollowFiles
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject

/**
 * Reads the files attached to a chat without following a link a Linux program put at the name, or a folder
 * it swapped for one between Locus's check and its open (#597; docs/design/linux-isolation.md, "Closing the
 * read race"). Where a file is decided by its path as named, below Locus's own folder (`/data/data/<app>` or
 * `/data/user/0/<app>`, which Linux can't name), never by where its folders lead:
 *
 * - below `files/workspace`, which Linux can write (attachments are Locus's copies in its `inbox/`): read
 *   through [Workspace.read], so only a link that stays inside the workspace is followed, and the workspace
 *   folder itself replaced with a link is refused;
 * - below `files/linux` (the rootfs, `/tmp`): read with [NoFollowFiles.openRead] anchored on `files/linux`;
 * - elsewhere in Locus's folder (a tool's picture, a page's picture), where Linux can't reach: opened with
 *   `O_NOFOLLOW`, so a link at its own name is still refused;
 * - anywhere else: refused.
 *
 * What it reads goes to a model provider (as an [AttachmentReader]), a coding agent, a published page, a
 * project's inbox or another app.
 */
class AttachmentFiles @Inject constructor(private val workspace: Workspace) : AttachmentReader {
    /** [file] read with [block], checked as the class says. Throws when it can't be read or is refused. */
    fun <T> read(file: File, block: (InputStream) -> T): T = open(file).use(block)

    /** [file] opened as [read] opens it, for a caller that hands the stream on; closing it closes the file. */
    fun open(file: File): InputStream = when (val at = place(file)) {
        Place.Workspace -> workspace.open(file)
        is Place.Linux -> try {
            NoFollowFiles.openRead(at.root, at.file)
        } catch (@Suppress("SwallowedException") e: NoFollowFiles.LinkException) {
            throw ToolException("${e.message} A program in Linux may have put it there.")
        }
        is Place.Private -> {
            val reading = NoFollowFiles.opener.openRead(at.file.toPath())
            object : FilterInputStream(reading.input) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        reading.close()
                    }
                }
            }
        }
        Place.Outside -> throw ToolException("'${file.name}' isn't one of Locus's files; Locus won't read it.")
    }

    /** [file]'s bytes, read as [read] does, or null when it is over [max] bytes. Throws when it can't be read or is refused. */
    fun readBytes(file: File, max: Long): ByteArray? = read(file) { AttachmentReader.readAtMost(it, max) }

    /** For a model request: [readBytes], or null for anything that can't be read (the attachment goes as a note). */
    override fun read(file: File, max: Long): ByteArray? = runCatching { readBytes(file, max) }.getOrNull()

    /**
     * Copies [file] into the stream [sink] opens (a document another app holds): [file] is opened first, as [open]
     * opens it, so a refusal leaves the destination unopened. False when [sink] opens nothing.
     */
    fun copyOut(file: File, sink: () -> OutputStream?): Boolean =
        open(file).use { input -> sink()?.use { out -> input.copyTo(out) } != null }

    /** [copyOut] into a document the system's picker just created, removed by [discard] when the copy fails ([fillPicked]). */
    fun saveOut(file: File, sink: () -> OutputStream?, discard: () -> Unit): Boolean = fillPicked(file, discard) { copyOut(file, sink) }

    private sealed interface Place {
        data object Workspace : Place

        /** Below `files/linux`: [root] is the folder right below it, the read's root. */
        data class Linux(val root: File, val file: File) : Place

        /** Elsewhere in Locus's own folder; [file] is the path as named there. */
        data class Private(val file: File) : Place

        data object Outside : Place
    }

    /**
     * Where [file] is, from its path as named: the first folder from the top that is Locus's own (its canonical
     * path is that of the workspace's grandparent; a link can't stand above it), then the names below that, as
     * written. A folder further down that leads elsewhere doesn't change where the file counts as being.
     */
    private fun place(file: File): Place {
        val named = file.absoluteFile.normalize()
        val filesDir = workspace.base.parentFile
        val appDir = filesDir?.parentFile
        val top = appDir?.let { app ->
            generateSequence(named.parentFile) { it.parentFile }.toList().asReversed()
                .firstOrNull { dir -> runCatching { dir.canonicalFile == app }.getOrDefault(false) }
        }
        val below = top?.let { named.relativeTo(it).path.split(File.separatorChar) }.orEmpty()
        return when {
            top == null || filesDir == null -> Place.Outside
            below.size < 2 || below[0] != filesDir.name -> Place.Private(named)
            below[1] == workspace.base.name -> Place.Workspace
            below[1] != LINUX -> Place.Private(named)
            // files/linux/<root>/<file>: a file directly in files/linux, or in no root below it, isn't read.
            below.size < LINUX_DEPTH -> Place.Outside
            else -> Place.Linux(File(top, "${below[0]}/$LINUX/${below[2]}"), named)
        }
    }

    private companion object {
        /** Linux's folder in `files/`: the rootfs and `/tmp` are below it. */
        const val LINUX = "linux"

        /** Names in the shortest path below Locus's folder that is a file in one of Linux's roots. */
        const val LINUX_DEPTH = 4
    }
}

/**
 * Fills a document the system's "Save as" picker just created, by [copy] (which opens [file] before the document):
 * when [file] is refused as read through a link, or the copy fails, the document, still empty or partly written,
 * is removed by [discard], and the failure comes back as a [ToolException] saying why. False when nothing opened.
 */
internal inline fun fillPicked(file: File, discard: () -> Unit, copy: () -> Boolean): Boolean =
    try {
        copy()
    } catch (e: ToolException) {
        runCatching(discard)
        throw e
    } catch (@Suppress("SwallowedException") e: java.io.IOException) {
        runCatching(discard)
        throw ToolException(e.message ?: "Couldn't copy '${file.name}'.")
    }
