package dev.locus.core.data.remote

import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Settles the intents a sync that was cut off left in its journal ([SyncState.pending]), at the start of the next
 * up or down, before anything else (docs/design/remote-execution.md, "Interrupted syncs"). A change that was made
 * becomes agreed, so the next sync knows the file; one that wasn't is dropped, and the usual rules then apply.
 * Nothing is uploaded, downloaded over or deleted here, except putting back a file an upload or delete had moved aside, or taking away the one an upload replaced.
 *
 * A lookup that fails throws and keeps every intent: the sync stops rather than guess.
 */
internal class SyncSettle(private val sync: RemoteSync, private val journal: SyncJournal, private val onConflict: (String) -> Unit = {}) {
    private sealed interface Outcome {
        /** The change was made: both sides have [synced]. */
        data class Agreed(val synced: SyncState.Synced) : Outcome

        /** The file is gone on the side the change was for: neither known nor pending. */
        data object Forgotten : Outcome

        /** Not made, or not by Locus: the intent goes, and what the state knows stays. */
        data object Settled : Outcome
    }

    suspend fun settle(loaded: SyncState): SyncState {
        if (loaded.pending.isEmpty()) return loaded
        // Renames first, one by one: the other intents' paths may be under their new names.
        val state = SyncCaseRename(sync, journal).settle(loaded)
        // Paths with a part of the same fold as another known or uploaded one's: those are checked for their spelling.
        val twins = RemoteNames.suspects(state.files.keys + state.pending.filterValues { it.kind == SyncState.Pending.Kind.UPLOAD }.keys)
        val known = Known(state.files, twins, RemoteNames.folders(state.files.keys), RemoteNames(sync.fs, sync.remoteRoot))
        val outcomes = ConcurrentHashMap<String, Outcome>()
        SftpTransfer.forEachConcurrent(state.pending.entries.toList(), SftpTransfer.PARALLEL_REQUESTS) { (path, intent) ->
            outcomes[path] = outcome(path, intent, known)
        }
        val files = state.files.toMutableMap()
        for ((path, intent) in state.pending) {
            val o = outcomes.getValue(path)
            // A pull that replaced a file changed on both sides: its copy is in the trash now, so the user is told.
            if (intent.kind == SyncState.Pending.Kind.PULL && intent.conflict && o != Outcome.Settled) onConflict(path)
            when (o) {
                is Outcome.Agreed -> {
                    files[path] = o.synced
                    journal.agreed(path, o.synced)
                }
                Outcome.Forgotten -> {
                    files.remove(path)
                    journal.forgotten(path)
                }
                Outcome.Settled -> journal.settled(path)
            }
        }
        return state.copy(files = files, pending = emptyMap())
    }

    /**
     * What the state knows, for an upload's settle: the [files], the paths whose spelling must be checked, and the
     * [folders] of known files. [names] is for the spelling of other folders, which settling uploads never changes.
     */
    private class Known(val files: Map<String, SyncState.Synced>, val twins: Set<String>, val folders: Set<String>, val names: RemoteNames)

    private suspend fun outcome(path: String, intent: SyncState.Pending, known: Known): Outcome = when {
        !RemoteSync.isSafeRelative(path) -> Outcome.Settled
        intent.kind == SyncState.Pending.Kind.UPLOAD -> uploaded(path, intent, known)
        intent.kind == SyncState.Pending.Kind.PULL -> pulled(path, intent)
        intent.kind == SyncState.Pending.Kind.DELETE_REMOTE -> deletedThere(path, known.files[path])
        // Gone from the phone: the delete was made. Still there: not made, or put back since. The entry stays and the
        // usual rules decide: the next down deletes it again (to the trash) when its hash is the known one, and keeps
        // it when it differs; it is never brought back to the machine on a guess.
        else -> if (sync.local(path)?.exists() == false) Outcome.Forgotten else Outcome.Settled
    }

    /**
     * An upload: after putting back what a replace cut off between its renames left (only the file it replaced, #830),
     * the machine's file is either gone (forgotten, with any known entry, so it is a new file to the next upload rather
     * than one "deleted on the machine"), or Locus's exactly when it has the intent's size and hash. Known stamps don't
     * settle it on their own: SFTP mtimes are in seconds, so a file placed in the same second with the same size looks
     * the same. A folder there is settled; so is a file the machine only finds under another spelling.
     */
    private suspend fun uploaded(path: String, intent: SyncState.Pending, known: Known): Outcome {
        val remote = sync.remote(path)
        val replaced = if (intent.existed) Expected.Stat(intent.remoteSize, intent.remoteMtime) else Expected.Nothing
        sync.fs.recover(remote, replaced, known.files[path]?.hash)
        val stat = sync.fs.stat(remote)
        // SFTP mtimes are in seconds: with the intent's size, the known stamps can't rule out that Locus placed it.
        val hash = if (stat != null && !stat.folder && stat.size == intent.size) sync.fs.hashOf(remote) else null
        val made = hash != null && hash == intent.hash && spelled(path, known)
        if (made) clearReplaced(remote, replaced, known.files[path]?.hash)
        return when {
            stat == null -> Outcome.Forgotten
            made -> Outcome.Agreed(SyncState.Synced(intent.hash, intent.size, intent.mtime, stat.size, stat.mtime, unsure = true))
            else -> Outcome.Settled
        }
    }

    /** The upload was made but cut off before the old file it had moved aside was deleted: that goes now, if it is just that file. */
    private suspend fun clearReplaced(remote: String, replaced: Expected, knownHash: String?) {
        val backup = remote.substringBeforeLast('/') + "/" + SftpFs.OLD_PREFIX + remote.substringAfterLast('/')
        val old = if (replaced is Expected.Stat && knownHash != null) sync.fs.stat(backup)?.takeIf(replaced::matches) else null
        if (old != null && sync.fs.hashOrNull(backup) == knownHash) sync.fs.remove(backup)
    }

    /**
     * A delete on the machine: one cut off with the file only moved aside has it put back first, so the usual rules decide
     * about it again. A folder there now: the file is gone all the same.
     */
    private suspend fun deletedThere(path: String, known: SyncState.Synced?): Outcome {
        val remote = sync.remote(path)
        if (known != null) sync.fs.recover(remote, Expected.Stat(known.remoteSize, known.remoteMtime), known.hash)
        return if (sync.fs.stat(remote)?.folder != false) Outcome.Forgotten else Outcome.Settled
    }

    /**
     * Whether the machine has [path] spelled exactly so: asked when another known path has the same fold (#832), and for
     * the folder of a new file when no known file is in it (#870).
     */
    private suspend fun spelled(path: String, known: Known): Boolean {
        val folder = path.substringBeforeLast('/', "")
        val spelling = when {
            path in known.twins -> RemoteNames(sync.fs, sync.remoteRoot).spell(path)
            path in known.files || folder.isEmpty() || folder in known.folders -> RemoteNames.Spelling.Exact
            else -> known.names.spell(folder)
        }
        return spelling == RemoteNames.Spelling.Exact
    }

    /**
     * A pull: made if the phone's file has the pulled hash now (agreed, with the machine's stamps it was pulled at).
     * Otherwise the phone's file is as it was right before (not applied: settled), or it was touched since (applied
     * and then put back, edited or deleted, or edited before): forgotten, so the next up keeps the machine's file and
     * the next down handles a different phone file as a conflict, both kept and told, never a silent replacement.
     */
    private fun pulled(path: String, intent: SyncState.Pending): Outcome {
        val local = sync.local(path) ?: return Outcome.Settled
        val file = local.takeIf { it.isFile }
        val hash = file?.let { f -> sync.checked(path, mutableListOf()) { sync.open(f).use(RemoteSync::sha256) } }
        val untouched = if (intent.existed) file != null && file.length() == intent.size && file.lastModified() == intent.mtime else !local.exists()
        return when {
            file != null && hash == intent.hash ->
                Outcome.Agreed(SyncState.Synced(intent.hash, file.length(), sync.phoneMtime(file.lastModified()), intent.remoteSize, intent.remoteMtime, unsure = true))
            untouched -> Outcome.Settled
            else -> Outcome.Forgotten
        }
    }
}

/** The SHA-256 of the machine's file at [path], streamed: nothing is written on the phone. */
internal suspend fun RemoteFs.hashOf(path: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val sink = object : OutputStream() {
        override fun write(b: Int) = digest.update(b.toByte())

        override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
    }
    download(path, sink, RemoteSync.MAX_FILE)
    return RemoteSync.hex(digest)
}
