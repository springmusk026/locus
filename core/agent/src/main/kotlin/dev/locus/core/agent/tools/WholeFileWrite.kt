package dev.locus.core.agent.tools

import dev.locus.core.agent.ToolException
import java.io.File

/**
 * A coding agent's write of a whole workspace file, with write_file's care: text that isn't UTF-8 isn't damaged, and a
 * write that fails puts the earlier version back.
 */
object WholeFileWrite {
    /** A file that changed: its path and earlier version as [FileChange] keeps them, and what the write left there. */
    class Change(val path: String, val existedBefore: Boolean, val beforeTrashId: String?, val left: LeftState?)

    /** The [change] to record, if any; [failure] is why the write didn't work. */
    class Written(val change: Change?, val failure: Exception?)

    /** Writes [content] to [file]. Throws, with nothing changed, when [file] can't be read or kept first. */
    fun write(ws: Workspace, file: File, content: String): Written {
        val target = FileEdit(ws, FileReads(), file)
        val existed = file.exists()
        if (existed && REPLACEMENT in content && Utf8Text.decode(ws.readBytes(file)) == null) {
            throw ToolException(
                "${target.display} isn't UTF-8 text (it may be Latin-1 or Windows-1252), and this text has replacement characters where its " +
                    "other characters were, so it wasn't written. Convert the file to UTF-8 first.",
            )
        }
        val before = if (existed) target.backup() else null
        val touched = mutableListOf<Touched>()
        val failure = runCatching {
            if (before != null) {
                FailedWrites.replacing(ws, target, before, touched) { target.write(content) }
            } else {
                FailedWrites.creating(target.stored, touched, left = file::exists) { target.write(content) }
            }
            // What was written, not the file read back later: another app may save it in between.
            touched += Touched(target.stored, existed, before?.id, left = LeftState.of(content))
        }.exceptionOrNull()
        return Written(touched.singleOrNull()?.let { Change(it.path, it.existedBefore, it.beforeTrashId, it.left) }, failure?.let { it as? Exception ?: throw it })
    }

    private const val REPLACEMENT = '\uFFFD'
}
