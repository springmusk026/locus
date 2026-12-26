package dev.locus.core.agent.tools

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.model.FileTrees
import java.io.File

/** A move as `move_path` was asked for it: the two paths, and what they name when they are in a connected folder. */
internal class MoveAsked(val from: String, val to: String, val fromT: ConnectedFiles.Target?, val toT: ConnectedFiles.Target?, val overwrite: Boolean)

/**
 * A move in the workspace, in connected folders, or between them: a rename where the storage can, otherwise a copy and
 * a delete. One that fails leaves both ends as they were, or records and says what isn't ([Transfers]).
 */
internal class PathMove(private val ws: Workspace, private val c: ConnectedFiles?) {
    private val transfers = Transfers(ws, c)

    /** Does it, adding what it changed to [changes]. */
    fun run(asked: MoveAsked, changes: MutableList<Touched>): ToolResult {
        requireMovable(asked.fromT)
        requireConnectedDestination(c, asked.toT)
        val from = TransferEnd(asked.fromT, if (asked.fromT == null) ws.entry(asked.from) else null)
        val isFile = if (from.t != null) !c!!.existing(from.t).isDirectory else from.file!!.isFile && !FileTrees.isLink(from.file)
        val to = TransferEnd(asked.toT, if (asked.toT == null) ws.resolve(asked.to) else null)
        requireApart(from, to, asked)
        val target = to.t?.path ?: ws.relative(to.file!!)
        val occupied = transfers.exists(to)
        if (occupied && !asked.overwrite) throw ToolException("'$target' already exists. Set overwrite to true to replace it.")
        val fromStored = transfers.stored(from)
        val replaced = if (occupied) transfers.trash(to, TrashEntry.Reason.MOVED_OVER) else null
        val moved = move(Move(from, to, isFile, replaced, asked.from, target), changes)
        if (moved.kept != null) changes += touchedBy(moved, moved.kept, fromStored, to, replaced)
        val note = if (moved.renamedFrom(to)) " The storage app gave it that name instead of '${to.t!!.name}'." else moved.leftOut
        return ToolResult("Moved ${asked.from} → ${moved.at?.path ?: target}.$note")
    }

    private class Move(val from: TransferEnd, val to: TransferEnd, val isFile: Boolean, val replaced: TrashEntry?, val fromShown: String, val target: String)

    /** How a move went: the copy undo puts back for a file (null for a folder or a link), where the item is in a connected folder, and what a copy left out. */
    private class Moved(val kept: TrashEntry?, val at: ConnectedFiles.Target?, val leftOut: String = "") {
        /** Whether a storage app gave it another name than [to]'s. */
        fun renamedFrom(to: TransferEnd) = at != null && at != to.t
    }

    /** What moving a file changed, so it can be undone (folders aren't tracked). It is where [moved] says: maybe under another name than [to]'s. */
    private fun touchedBy(moved: Moved, kept: TrashEntry, fromStored: String, to: TransferEnd, replaced: TrashEntry?): List<Touched> {
        // What's at each end is known from the move itself, never read back: the kept copy is the moved file.
        val left = LeftState.of(ws.trashPayload(kept.id))
        val source = Touched(fromStored, existedBefore = true, beforeTrashId = kept.id, left = LeftState.Absent)
        if (!moved.renamedFrom(to)) return listOf(source, Touched(transfers.stored(to), existedBefore = replaced != null, beforeTrashId = replaced?.id, left = left))
        val over = replaced?.let { Touched(transfers.stored(to), existedBefore = true, beforeTrashId = it.id, left = LeftState.Absent) }
        return listOfNotNull(source, Touched(moved.at!!.path, existedBefore = false, beforeTrashId = null, left = left), over)
    }

    private fun requireMovable(fromT: ConnectedFiles.Target?) {
        fromT?.let { c!!.requireWritable(it); if (it.segments.isEmpty()) throw ToolException("A connected folder itself can't be moved.") }
    }

    private fun requireApart(from: TransferEnd, to: TransferEnd, asked: MoveAsked) {
        val problem = when {
            from.file == null -> null
            from.file == ws.resolve(".") -> "The workspace root cannot be moved."
            to.t != null && FileTrees.isLink(from.file) -> "'${asked.from}' is a link, which a connected folder can't hold. Copy what it leads to with copy_path instead."
            to.file != null && runCatching { from.file.canonicalFile == to.file }.getOrDefault(false) -> "'${asked.from}' and '${asked.to}' are the same item."
            else -> null
        }
        if (problem != null) throw ToolException(problem)
        if (intoItself(from, to)) throw ToolException("Cannot move a folder into itself.")
    }

    private fun move(m: Move, changes: MutableList<Touched>): Moved {
        val renamed = transfers.attempt(m.to, m.replaced, changes, isFolder = !m.isFile) { rename(m, changes) }
        if (renamed != null) return renamed
        val copying = transfers.copying(m.from, m.to)
        transfers.attempt(m.to, m.replaced, changes, isFolder = !m.isFile, copying) { transfers.copy(copying, m.from, m.to) }
        // The source goes to the trash: the copy kept there is what undo puts back.
        val trashed = try {
            transfers.trash(m.from, TrashEntry.Reason.MOVED_AWAY)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            changes += Touched(transfers.stored(m.to), existedBefore = m.replaced != null, beforeTrashId = m.replaced?.id, isDirectory = !m.isFile)
            throw ToolException("'${m.fromShown}' was copied to '${m.target}', but the original couldn't be removed: ${e.message ?: "the delete failed"}").apply { initCause(e) }
        }
        return Moved(trashed.takeIf { m.isFile }, m.to.t, leftOutNote(copying, "only in the copy in the trash"))
    }

    /** Moves by a rename; null when that isn't possible, so it takes a copy. */
    private fun rename(m: Move, changes: MutableList<Touched>): Moved? = when {
        sameFolderAndParent(m.from.t, m.to.t) -> renameConnected(m, changes)
        m.from.file != null && m.to.file != null -> renameFile(m)
        else -> null
    }

    private fun renameFile(m: Move): Moved? {
        ws.makeFolder(m.to.file!!.parentFile)
        val kept = if (m.isFile) ws.backup(m.from.file!!, TrashEntry.Reason.MOVED_AWAY) else null
        if (ws.renamer(m.from.file!!, m.to.file)) return Moved(kept, null)
        kept?.let { ws.purgeTrash(it.id) }
        return null
    }

    /** The provider's own rename: nothing is copied. A file keeps an earlier copy for undo. */
    private fun renameConnected(m: Move, changes: MutableList<Touched>): Moved {
        val from = m.from.t!!
        val to = m.to.t!!
        val kept = if (m.isFile) c!!.backup(from, TrashEntry.Reason.MOVED_AWAY) else null
        return try {
            Moved(kept, c!!.rename(from, to.name))
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            val source = runCatching { c!!.stat(from, fresh = true) }
            val gone = source.isSuccess && source.getOrNull() == null
            // Some storage apps report an error for a rename they made.
            if (gone && runCatching { c!!.stat(to, fresh = true) }.getOrNull() != null) return Moved(kept, to)
            if (kept != null && source.getOrNull() != null) ws.purgeTrash(kept.id)
            if (kept == null || source.getOrNull() != null) throw e
            changes += Touched(from.path, existedBefore = true, beforeTrashId = kept.id)
            throw ToolException("${e.message ?: "The rename failed."} '${from.path}' may be gone now; a copy of it is in the workspace trash.").apply { initCause(e) }
        }
    }
}

/** What moves and copies share: their ends, and putting things right when one fails. */
internal class Transfers(private val ws: Workspace, private val c: ConnectedFiles?) {
    fun exists(end: TransferEnd) = end.t?.let { c!!.stat(it, fresh = true) != null } ?: FileTrees.exists(end.file!!)

    fun stored(end: TransferEnd) = end.t?.path ?: ws.stored(end.file!!)

    fun trash(end: TransferEnd, reason: TrashEntry.Reason): TrashEntry = end.t?.let { c!!.trash(it, reason) } ?: ws.trash(end.file!!, reason)

    /** A copy from [from] to [to], with the limits of copies that touch a connected folder. */
    fun copying(from: TransferEnd, to: TransferEnd): Copying {
        val isFolder = from.t?.let { c!!.existing(it).isDirectory } ?: from.file!!.isDirectory
        val limits = when {
            to.t != null -> CopyLimits(perFile = ConnectedFiles.MAX_FILE_BYTES)
            from.t != null && isFolder -> CopyLimits()
            else -> null
        }
        return Copying(ws, c, limits)
    }

    /** Runs [copying], after a connected folder it reads was found to list only names it can tell apart. */
    fun copy(copying: Copying, from: TransferEnd, to: TransferEnd) {
        if (from.t != null && c!!.existing(from.t).isDirectory) c.requirePlainNames(from.t)
        copying.copy(from, to)
    }

    /**
     * Runs [block], which puts something at [to]. When it fails, what [copying] made goes and [replaced], which was
     * there before, comes back. If that can't be done, the change is recorded in [changes] and the error says so.
     */
    fun <T> attempt(to: TransferEnd, replaced: TrashEntry?, changes: MutableList<Touched>, isFolder: Boolean, copying: Copying? = null, block: () -> T): T = try {
        block()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        copying?.clear()
        val empty = runCatching { !exists(to) }.getOrDefault(false)
        val partly = !empty && copying?.made(to) == true
        val back = replaced == null || runCatching { putBack(replaced, to) }.isSuccess
        if (back && !partly) throw e
        changes += Touched(stored(to), replaced != null, replaced?.id, isDirectory = replaced?.isDirectory ?: isFolder, left = LeftState.Absent.takeIf { empty })
        val left = if (partly) " Part of it is at '${stored(to)}' now." else ""
        val kept = if (back) "" else " What was at '${stored(to)}' before is in the workspace trash, where the user can restore it."
        throw ToolException("${e.message ?: "The copy failed."}$left$kept").apply { initCause(e) }
    }

    private fun putBack(replaced: TrashEntry, to: TransferEnd) {
        if (to.t != null) c!!.bringBack(to.t, replaced) else ws.bringBack(to.file!!, replaced)
    }
}

/** A connected-folder destination must be writable, and inside the folder rather than the folder itself. */
internal fun requireConnectedDestination(c: ConnectedFiles?, toT: ConnectedFiles.Target?) {
    toT?.let { c!!.requireWritable(it); if (it.segments.isEmpty()) throw ToolException("'${it.path}' is the connected folder itself.") }
}

/** Whether [to] is [from] or inside it. */
internal fun intoItself(from: TransferEnd, to: TransferEnd): Boolean = when {
    from.t != null && to.t != null -> from.t.folder.id == to.t.folder.id && to.t.segments.take(from.t.segments.size) == from.t.segments
    from.file != null && to.file != null -> to.file.path.startsWith(from.file.path + File.separator)
    else -> false
}

/** Whether [fromT] and [toT] are in the same folder of the same connected folder, so a move is a rename. */
private fun sameFolderAndParent(fromT: ConnectedFiles.Target?, toT: ConnectedFiles.Target?): Boolean =
    fromT != null && toT != null && fromT.folder.id == toT.folder.id && fromT.parent == toT.parent

/** What a result adds when [copying] left links or special files out; [where] says where those are. */
internal fun leftOutNote(copying: Copying, where: String): String {
    fun note(count: Int, what: String) = if (count == 0) "" else " $count $what${if (count == 1) " wasn't" else "s weren't"} copied; ${if (count == 1) "it is" else "they are"} $where."
    return note(copying.linksLeftOut, "link") + note(copying.specialsLeftOut, "special file")
}
