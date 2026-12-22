package dev.locus.core.data.remote

import dev.locus.core.agent.ToolException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A file or folder renamed on the phone in case only (`Foo.kt` to `foo.kt`), renamed the same way on a machine whose
 * disk ignores case (#832). OpenSSH renames a file with link() and unlink(), which fails with "exists" when only the
 * case differs on such a disk, and a folder rename fails as the target "exists" too. So it goes through an aside name,
 * `.locus-old-case-<name>` in the same folder: anything already there is moved to a free name first, then the intent
 * is journaled (on disk), then both renames run together within the timeout [SftpReplace] uses.
 *
 * The intent ([SyncState.Pending.Kind.RENAME_REMOTE]) is kept under the new name. Once made, every known file at or
 * under the old name moves to the new one ([moveEntries]); its phone stamps are dropped so the phone's file is hashed
 * again, and the usual rules then see an edit on either side.
 */
internal class SyncCaseRename(private val sync: RemoteSync, private val journal: SyncJournal) {
    /**
     * Renames [from] to [to] there; false when the machine refuses (a program holds it open, no permission, a name too
     * long) and it is still, or again, under [from]. Throws when that can't be told, or the connection is gone.
     */
    suspend fun rename(from: String, to: String): Boolean {
        val aside = aside(from)
        val free = orRefused { if (sync.fs.stat(aside) != null) sync.fs.moveAside(aside) }
        if (free != null) return false
        journal.intents(mapOf(to to SyncState.Pending(SyncState.Pending.Kind.RENAME_REMOTE, "", from = from)), durable = true)
        val done = withContext(NonCancellable) {
            withTimeoutOrNull(SftpFs.RENAME_TIMEOUT_MS) {
                val refused = orRefused { sync.fs.rename(sync.remote(from), aside) }
                // Refused, or it can't be told: a lost connection makes this look fail too, and that throws.
                if (refused != null && sync.fs.stat(aside) == null) false else swapIn(aside, from, to)
            }
        }
        return done ?: throw java.io.IOException("SFTP: renaming $from to $to took over 20 s; the connection seems gone.")
    }

    /** The second rename; if it is refused, the old name is put back (false), and it throws when that fails too. */
    private suspend fun swapIn(aside: String, from: String, to: String): Boolean {
        val refused = orRefused { sync.fs.rename(aside, sync.remote(to)) } ?: return true
        if (orRefused { sync.fs.rename(aside, sync.remote(from)) } != null) throw refused
        return false
    }

    /** What [block] failed with, or null when it went through. */
    private suspend fun orRefused(block: suspend () -> Unit): Exception? = try {
        block()
        null
    } catch (e: ToolException) {
        e
    } catch (e: java.io.IOException) {
        e
    }

    /**
     * The renames a sync cut off had journaled, one by one, before any other intent: the second rename is finished if
     * only the first was made; then, if the machine spells the new name exactly, the entries move to it. Otherwise
     * the rename wasn't made and the entries stay. Right whatever journal line it was cut after.
     */
    suspend fun settle(state: SyncState): SyncState {
        val renames = state.pending.filterValues { it.kind == SyncState.Pending.Kind.RENAME_REMOTE }
        if (renames.isEmpty()) return state
        val files = state.files.toMutableMap()
        for ((to, intent) in renames) {
            val from = intent.from
            if (from != null && RemoteSync.isSafeRelative(from) && RemoteSync.isSafeRelative(to)) finish(files, from, to)
            journal.settled(to)
        }
        return state.copy(files = files, pending = state.pending - renames.keys)
    }

    private suspend fun finish(files: MutableMap<String, SyncState.Synced>, from: String, to: String) {
        val aside = aside(from)
        if (sync.fs.stat(sync.remote(to)) == null && sync.fs.stat(aside) != null) swapIn(aside, from, to)
        if (RemoteNames(sync.fs, sync.remoteRoot).spell(to) == RemoteNames.Spelling.Exact) moveEntries(files, from, to)
    }

    /** Every known file at or under [from] is known at the same place under [to] instead, to be hashed again on the phone. */
    fun moveEntries(files: MutableMap<String, SyncState.Synced>, from: String, to: String) {
        for (path in files.keys.filter { it == from || it.startsWith("$from/") }) {
            val moved = to + path.removePrefix(from)
            val entry = files.getValue(path).copy(mtime = RemoteSync.REHASH)
            files[moved] = entry
            journal.agreed(moved, entry)
            files.remove(path)
            journal.forgotten(path)
        }
    }

    private fun aside(from: String) = sync.remote(from).substringBeforeLast('/') + "/" + SftpFs.CASE_PREFIX + from.substringAfterLast('/')
}
