package dev.locus.core.agent.tools

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.model.FileTrees
import java.io.File

/** A move as `move_path` was asked for it: the two paths, and what they name when they are in a connected folder. */
internal class MoveAsked(val from: String, val to: String, val fromT: ConnectedFiles.Target?, val toT: ConnectedFiles.Target?, val overwrite: Boolean)

/** A move with a connected folder at either end: a rename inside one folder, otherwise a copy and a delete. */
internal class ConnectedMove(private val ws: Workspace, private val c: ConnectedFiles) {
    /** Does it, adding what it changed to [changes]. */
    fun run(asked: MoveAsked, changes: MutableList<Touched>): ToolResult {
        val fromT = asked.fromT
        val toT = asked.toT
        requireMovable(fromT)
        requireConnectedDestination(c, toT)
        val fromFile = if (fromT == null) ws.entry(asked.from) else null
        val fromEntry = fromT?.let(c::existing)
        requireNotRoot(fromFile)
        requireNoLink(fromFile, asked.from)
        val toFile = if (toT == null) ws.resolve(asked.to) else null
        if (intoItself(fromT, toT)) throw ToolException("Cannot move a folder into itself.")
        val to = TransferEnd(toT, toFile)
        val toExists = exists(to)
        val target = toT?.path ?: ws.relative(toFile!!)
        if (toExists && !asked.overwrite) throw ToolException("'$target' already exists. Set overwrite to true to replace it.")
        val isFile = fromEntry?.isDirectory == false || fromFile?.isFile == true
        val from = TransferEnd(fromT, fromFile)
        val fromStored = stored(from)
        val replaced = if (!toExists) null else trashMovedOver(to)
        val moved = move(from, to, isFile)
        if (moved.kept != null) changes += touchedBy(moved, moved.kept, fromStored, to, replaced)
        val note = if (moved.renamedFrom(to)) " The storage app gave it that name instead of '${toT!!.name}'." else linksNote(moved.linksLeftOut, "they are only in the copy in the trash")
        return ToolResult("Moved ${asked.from} → ${moved.at?.path ?: target}.$note")
    }

    /** What moving a file changed, so it can be undone (folders aren't tracked). It is where [moved] says: maybe under another name than [to]'s. */
    private fun touchedBy(moved: Moved, kept: TrashEntry, fromStored: String, to: TransferEnd, replaced: TrashEntry?): List<Touched> {
        val over = replaced?.let { Touched(stored(to), existedBefore = true, beforeTrashId = it.id, left = LeftState.Absent) }
        val left = LeftState.of(ws.trashPayload(kept.id))
        val source = Touched(fromStored, existedBefore = true, beforeTrashId = kept.id, left = LeftState.Absent)
        return if (moved.renamedFrom(to)) {
            listOfNotNull(source, Touched(moved.at!!.path, existedBefore = false, beforeTrashId = null, left = left), over)
        } else {
            listOf(source, Touched(stored(to), existedBefore = replaced != null, beforeTrashId = replaced?.id, left = left))
        }
    }

    private fun requireNoLink(fromFile: File?, from: String) {
        if (fromFile != null && FileTrees.isLink(fromFile)) throw ToolException("'$from' is a link, which a connected folder can't hold. Copy what it leads to with copy_path instead.")
    }

    /** How a move went: the copy undo puts back for a file (null for a folder), where the item is in a connected folder, and the links a copy left out. */
    private class Moved(val kept: TrashEntry?, val at: ConnectedFiles.Target?, val linksLeftOut: Int = 0) {
        /** Whether a storage app gave it another name than [to]'s. */
        fun renamedFrom(to: TransferEnd) = at != null && at != to.t
    }

    private fun exists(end: TransferEnd) = end.t?.let { c.stat(it, fresh = true) != null } ?: FileTrees.exists(end.file!!)

    private fun stored(end: TransferEnd) = end.t?.path ?: ws.stored(end.file!!)

    private fun requireMovable(fromT: ConnectedFiles.Target?) {
        fromT?.let { c.requireWritable(it); if (it.segments.isEmpty()) throw ToolException("A connected folder itself can't be moved.") }
    }

    private fun requireNotRoot(fromFile: File?) {
        if (fromFile != null && fromFile == ws.resolve(".")) throw ToolException("The workspace root cannot be moved.")
    }

    private fun trashMovedOver(to: TransferEnd): TrashEntry =
        to.t?.let { c.trash(it, TrashEntry.Reason.MOVED_OVER) } ?: ws.trash(to.file!!, TrashEntry.Reason.MOVED_OVER)

    private fun move(from: TransferEnd, to: TransferEnd, isFile: Boolean): Moved {
        if (sameFolderAndParent(from.t, to.t)) {
            // The provider's own rename: nothing is copied. A file keeps an earlier copy for undo.
            val kept = if (isFile) c.backup(from.t!!, TrashEntry.Reason.MOVED_AWAY) else null
            return Moved(kept, c.rename(from.t!!, to.t!!.name))
        }
        val linksLeftOut = copyBetween(ws, c, from, to, isFile)
        // The source goes to the trash: the copy kept there is what undo puts back.
        val trashed = from.t?.let { c.trash(it, TrashEntry.Reason.MOVED_AWAY) } ?: ws.trash(from.file!!, TrashEntry.Reason.MOVED_AWAY)
        return Moved(trashed.takeIf { isFile }, to.t, linksLeftOut)
    }
}

/** One end of a move or copy: a path in a connected folder ([t]), or else in the workspace ([file]). */
internal class TransferEnd(val t: ConnectedFiles.Target?, val file: File?)

internal fun requireConnectedDestination(c: ConnectedFiles, toT: ConnectedFiles.Target?) {
    toT?.let { c.requireWritable(it); if (it.segments.isEmpty()) throw ToolException("'${it.path}' is the connected folder itself.") }
}

/** Whether [toT] is [fromT] or inside it, in the same connected folder. */
internal fun intoItself(fromT: ConnectedFiles.Target?, toT: ConnectedFiles.Target?): Boolean =
    fromT != null && toT != null && fromT.folder.id == toT.folder.id && toT.segments.take(fromT.segments.size) == fromT.segments

/** Whether [fromT] and [toT] are in the same folder of the same connected folder, so a move is a rename. */
internal fun sameFolderAndParent(fromT: ConnectedFiles.Target?, toT: ConnectedFiles.Target?): Boolean =
    fromT != null && toT != null && fromT.folder.id == toT.folder.id && fromT.parent == toT.parent

/** What a result adds when a copy into a connected folder left out [count] symbolic links; [why] ends the sentence. */
internal fun linksNote(count: Int, why: String): String =
    if (count == 0) "" else " $count ${if (count == 1) "link wasn't" else "links weren't"} copied; $why."

/**
 * Copies [from] to [to], at least one of them in a connected folder; [fromIsFile] says whether a connected source is a
 * file. Returns how many symbolic links were left out.
 */
internal fun copyBetween(ws: Workspace, c: ConnectedFiles, from: TransferEnd, to: TransferEnd, fromIsFile: Boolean): Int {
    if (to.t != null && from.t == null) return c.copyIn(from.file!!, to.t)
    when {
        from.t != null && to.t != null -> c.copyWithin(from.t, to.t)
        fromIsFile -> ws.write(to.file!!) { out -> c.open(from.t!!).use { it.copyTo(out) } }
        else -> c.copyOut(from.t!!, to.file!!)
    }
    return 0
}
