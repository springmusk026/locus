package dev.locus.core.agent.tools

import java.io.File

/**
 * An existing text file the write and edit tools change: a workspace file ([FileEdit]) or one in a
 * connected folder ([ConnectedEdit]). Each keeps its earlier version in the trash before a change.
 */
internal sealed interface EditTarget {
    /** Its path as the agent sees it. */
    val display: String

    /** The key [FileReads] knows it by, and locks it by ([FileReads.locked]). */
    val key: String

    /** Its path as change records keep it (the whole workspace's, or `folders/<name>/…`). */
    val stored: String

    /** Where its content came from is remembered under this key ([FileOrigins]). */
    val originKey: String

    fun state(chat: String): FileReads.State

    fun record(chat: String)

    /** Its text; a [dev.locus.core.agent.ToolException] when it isn't UTF-8, which an edit would damage. */
    fun readText(): String

    fun backup(): TrashEntry

    fun write(text: String)

    /** Puts [kept] (the copy [backup] made) back after a write that failed, if it's needed; whether the file holds it now. */
    fun putBack(kept: File): Boolean
}

internal class FileEdit(private val ws: Workspace, private val reads: FileReads, val file: File) : EditTarget {
    override val display get() = ws.relative(file)
    override val key: String get() = file.canonicalPath
    override val stored get() = ws.stored(file)
    override val originKey get() = ws.originKey(file)
    override fun state(chat: String) = reads.state(chat, file)
    override fun record(chat: String) = reads.record(chat, file)
    override fun readText() = Utf8Text.decode(ws.readBytes(file)) ?: throw Utf8Text.refusal(display, connected = false)
    override fun backup() = ws.backup(file, TrashEntry.Reason.OVERWRITTEN)
    override fun write(text: String) = ws.writeText(file, text)
    override fun putBack(kept: File): Boolean {
        if (!holds(kept)) ws.write(file) { out -> kept.inputStream().use { it.copyTo(out) } }
        return holds(kept)
    }

    private fun holds(kept: File) = ws.read(file) { FailedWrites.same(it, kept.inputStream()) }
}

internal class ConnectedEdit(private val c: ConnectedFiles, private val reads: FileReads, val target: ConnectedFiles.Target) : EditTarget {
    /** The bytes last read or written, so recording the read doesn't read the file again. */
    private var last: ByteArray? = null

    override val display get() = target.path
    override val key get() = target.readKey
    override val stored get() = target.path
    override val originKey get() = target.originKey
    override fun state(chat: String) = c.readState(reads, chat, target)
    override fun record(chat: String) = c.recordRead(reads, chat, target, last ?: c.readBytes(target))
    override fun readText() = Utf8Text.decode(c.readBytes(target).also { last = it }) ?: throw Utf8Text.refusal(display, connected = true)
    override fun backup() = c.backup(target, TrashEntry.Reason.OVERWRITTEN)
    override fun write(text: String) {
        val bytes = text.toByteArray()
        c.requireWritable(target)
        c.writeFile(target, bytes)
        last = bytes
    }

    override fun putBack(kept: File): Boolean {
        if (!holds(kept)) c.write(target) { kept.inputStream() }
        return holds(kept)
    }

    private fun holds(kept: File) = FailedWrites.same(c.open(target), kept.inputStream())
}
