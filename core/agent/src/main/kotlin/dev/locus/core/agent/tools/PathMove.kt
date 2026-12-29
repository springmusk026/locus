package dev.locus.core.agent.tools

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.model.FileTrees
import java.io.File
import java.io.InputStream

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
        requireNoOverlap(c, from.t, to.t)
        val target = to.t?.path ?: ws.relative(to.file!!)
        val occupied = transfers.exists(to)
        if (occupied && !asked.overwrite) throw ToolException("'$target' already exists. Set overwrite to true to replace it.")
        val fromStored = transfers.stored(from)
        val seen = surveyed(from, to)
        val replaced = if (occupied) transfers.trash(to, TrashEntry.Reason.MOVED_OVER) else null
        val moved = move(Move(from, to, isFile, replaced, asked.from, target, seen), changes)
        if (moved.kept != null) changes += touchedBy(moved, moved.kept, fromStored, to, replaced)
        val note = if (moved.renamedFrom(to)) " The storage app gave it that name instead of '${to.t!!.name}'." else moved.leftOut
        return ToolResult("Moved ${asked.from} → ${moved.at?.path ?: target}.$note")
    }

    /** [from] now, unless a rename will do. Looked at before the destination makes way: a folder that can't be copied whole is refused with nothing touched. */
    private fun surveyed(from: TransferEnd, to: TransferEnd): Survey? {
        val onDisk = from.t == null && to.t == null
        return if (onDisk || sameFolderAndParent(from.t, to.t)) null else transfers.survey(from)
    }

    private class Move(val from: TransferEnd, val to: TransferEnd, val isFile: Boolean, val replaced: TrashEntry?, val fromShown: String, val target: String, val seen: Survey?)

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

    private fun nested(from: TransferEnd, to: TransferEnd, asked: MoveAsked): String? = when {
        intoItself(from, to) -> "Cannot move a folder into itself."
        intoItself(to, from) -> "'${asked.from}' is inside '${asked.to}', so it can't replace it. Move it somewhere else first."
        else -> null
    }

    private fun requireApart(from: TransferEnd, to: TransferEnd, asked: MoveAsked) {
        val problem = when {
            from.file == null -> null
            from.file == ws.resolve(".") -> "The workspace root cannot be moved."
            to.t != null && FileTrees.isLink(from.file) -> "'${asked.from}' is a link, which a connected folder can't hold. Copy what it leads to with copy_path instead."
            to.t != null && isSpecial(from.file) -> "'${asked.from}' is a socket or pipe, which a connected folder can't hold."
            to.file != null && runCatching { from.file.canonicalFile == to.file }.getOrDefault(false) -> "'${asked.from}' and '${asked.to}' are the same item."
            else -> null
        } ?: nested(from, to, asked)
        if (problem != null) throw ToolException(problem)
    }

    private fun move(m: Move, changes: MutableList<Touched>): Moved {
        val renamed = transfers.attempt(m.to, m.replaced, changes, isFolder = !m.isFile) { rename(m, changes) }
        if (renamed != null) return renamed
        val (copying, seen) = transfers.attempt(m.to, m.replaced, changes, isFolder = !m.isFile) {
            transfers.copying(m.from, m.to) to (m.seen ?: transfers.survey(m.from))
        }
        transfers.attempt(m.to, m.replaced, changes, isFolder = !m.isFile, copying) {
            transfers.carry(m.from, m.to)
            copying.copy(m.from, m.to)
        }
        // The source goes to the trash: the copy kept there is what undo puts back.
        val trashed = try {
            transfers.trash(m.from, TrashEntry.Reason.MOVED_AWAY, ConnectedFiles.Copied(seen) { transfers.open(m.to) })
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            changes += Touched(transfers.stored(m.to), existedBefore = m.replaced != null, beforeTrashId = m.replaced?.id, isDirectory = !m.isFile)
            throw ToolException("'${m.fromShown}' was copied to '${m.target}', but the original couldn't be removed: ${whyNotRemoved(e, m.target)}").apply { initCause(e) }
        }
        if (transfers.isCutShort(m.to, trashed)) {
            if (m.isFile) changes += Touched(transfers.stored(m.from), existedBefore = true, beforeTrashId = trashed.id, left = LeftState.Absent)
            changes += Touched(transfers.stored(m.to), existedBefore = m.replaced != null, beforeTrashId = m.replaced?.id, isDirectory = !m.isFile)
            throw ToolException("'${m.fromShown}' was moved to '${m.target}', but the storage app doesn't show all of it there. The whole copy is in the workspace trash, where the user can restore it.")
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
        transfers.carry(m.from, m.to)
        val kept = if (m.isFile) ws.backup(m.from.file!!, TrashEntry.Reason.MOVED_AWAY) else null
        if (ws.renamer(m.from.file!!, m.to.file)) {
            transfers.forget(m.from)
            return Moved(kept, null)
        }
        transfers.forget(m.to)
        kept?.let { ws.purgeTrash(it.id) }
        return null
    }

    /** Where the rename put it: the storage app may pick another name than [to]'s, and then nothing is there. */
    private fun renamed(m: Move, from: ConnectedFiles.Target, to: ConnectedFiles.Target) =
        c!!.rename(from, to.name).also { if (it != to) transfers.forget(m.to) }

    /** The provider's own rename: nothing is copied. A file keeps an earlier copy for undo. */
    private fun renameConnected(m: Move, changes: MutableList<Touched>): Moved {
        val from = m.from.t!!
        val to = m.to.t!!
        // Before the rename, which may be made and still reported as failed ([Transfers.attempt] takes it back when it isn't made).
        transfers.carry(m.from, m.to)
        val kept = if (m.isFile) c!!.backup(from, TrashEntry.Reason.MOVED_AWAY) else null
        return try {
            Moved(kept, renamed(m, from, to))
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            val source = runCatching { c!!.stat(from, fresh = true, all = true) }
            val gone = source.isSuccess && source.getOrNull() == null
            // Some storage apps report an error for a rename they made.
            if (gone && runCatching { c!!.stat(to, fresh = true) }.getOrNull() != null) return Moved(kept, to).also { transfers.forget(m.from) }
            if (kept != null && source.getOrNull() != null) ws.purgeTrash(kept.id)
            if (kept == null || source.getOrNull() != null) throw e
            changes += Touched(from.path, existedBefore = true, beforeTrashId = kept.id)
            throw ToolException("${e.message ?: "The rename failed."} '${from.path}' may be gone now; a copy of it is in the workspace trash.").apply { initCause(e) }
        }
    }
}

/** After [ChangedMeanwhileException], a second try at the same move would find the copy at [target] in its way, or replace it. */
private fun whyNotRemoved(e: Exception, target: String): String =
    if (e is ChangedMeanwhileException) "it changed while it was copied. '$target' may not have the change, so compare the two before removing either." else e.message ?: "the delete failed"

/** What moves and copies share: their ends, and putting things right when one fails. */
internal class Transfers(private val ws: Workspace, private val c: ConnectedFiles?) {
    fun exists(end: TransferEnd) = end.t?.let { c!!.stat(it, fresh = true, all = true) != null } ?: FileTrees.exists(end.file!!)

    fun stored(end: TransferEnd) = end.t?.path ?: ws.stored(end.file!!)

    /** Before [to] gets what [from] holds: what is remembered about where that came from goes with it ([FileOrigins]). */
    fun carry(from: TransferEnd, to: TransferEnd) = ws.origins.copied(ws.originKey(from), ws.originKey(to))

    /** Nothing is at [end] any more. */
    fun forget(end: TransferEnd) = ws.origins.forget(ws.originKey(end))

    /** Moves [end] to the trash; refused when it isn't as when it was [copied], so the copy would miss something. */
    fun trash(end: TransferEnd, reason: TrashEntry.Reason, copied: ConnectedFiles.Copied? = null): TrashEntry {
        if (end.t != null) return c!!.trash(end.t, reason, copied)
        copied?.seen?.requireSame(Survey.of(end.file!!), stored(end))
        return ws.trash(end.file!!, reason)
    }

    fun open(end: TransferEnd): InputStream = end.t?.let { c!!.open(it) } ?: ws.open(end.file!!)

    /** Whether [to], in a connected folder, is seen to lack something of its whole copy [kept]. False when that can't be told. */
    fun isCutShort(to: TransferEnd, kept: TrashEntry): Boolean {
        val payload = ws.trashPayload(kept.id)
        return to.t != null && payload != null && runCatching { !c!!.isWhole(to.t, payload) }.getOrDefault(false)
    }

    fun survey(end: TransferEnd): Survey = end.t?.let { c!!.survey(it) } ?: Survey.of(end.file!!)

    /** A copy from [from] to [to], with the limits of copies that touch a connected folder. */
    fun copying(from: TransferEnd, to: TransferEnd): Copying {
        if (from.file != null && isSpecial(from.file)) throw ToolException("'${stored(from)}' is a socket or pipe, which holds nothing to copy.")
        val isFolder = from.t?.let { c!!.existing(it).isDirectory } ?: from.file!!.isDirectory
        val limits = when {
            to.t != null -> CopyLimits(perFile = ConnectedFiles.MAX_FILE_BYTES)
            from.t != null && isFolder -> CopyLimits()
            else -> null
        }
        return Copying(ws, c, limits)
    }

    /**
     * Runs [block], which puts something at [to]. When it fails, what [copying] made goes and [replaced], which was
     * there before, comes back. If that can't be done, the change is recorded in [changes] and the error says so.
     */
    fun <T> attempt(to: TransferEnd, replaced: TrashEntry?, changes: MutableList<Touched>, isFolder: Boolean, copying: Copying? = null, block: () -> T): T = try {
        block()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        copying?.clear()
        val partly = runCatching { exists(to) }.getOrDefault(true) && copying?.made(to) == true
        if (!partly) forget(to)
        val back = replaced == null || runCatching { putBack(replaced, to) }.isSuccess
        val empty = runCatching { !exists(to) }.getOrDefault(false)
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

/** What [FileOrigins] knows [end] by. */
internal fun Workspace.originKey(end: TransferEnd): String = end.t?.originKey ?: originKey(end.file!!)

/** A connected-folder destination must be writable, and inside the folder rather than the folder itself. */
internal fun requireConnectedDestination(c: ConnectedFiles?, toT: ConnectedFiles.Target?) {
    toT?.let { c!!.requireWritable(it); if (it.segments.isEmpty()) throw ToolException("'${it.path}' is the connected folder itself.") }
}

/** Refuses two connected folders where one may be inside the other: the same item then has two paths, which can't be told apart by name. */
internal fun requireNoOverlap(c: ConnectedFiles?, from: ConnectedFiles.Target?, to: ConnectedFiles.Target?) {
    if (from != null && to != null && c!!.overlap(from.folder, to.folder)) {
        throw ToolException(
            "The connected folders '${from.folder.name}' and '${to.folder.name}' may be one inside the other, so Locus can't tell their items apart. " +
                "Give both paths in the outer one, or ask the user to do this in their Files app.",
        )
    }
}

/** A socket, a pipe or the like: neither a file, a folder nor a link. */
internal fun isSpecial(file: File): Boolean = FileTrees.exists(file) && !FileTrees.isLink(file) && !file.isFile && !file.isDirectory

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
