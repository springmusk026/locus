package dev.locus.core.data.remote

/**
 * A file that became a folder on the phone, or a folder that became a file, in one [SyncUp] (#831; docs/design/
 * remote-execution.md, "A file that becomes a folder"). The machine's old one goes first, with the checks and journal
 * lines of any delete there ([SyncDeletes]), so the new one can be put in its place. When the old one changed on the
 * machine, or holds anything Locus doesn't know, nothing of it is deleted and the new one is [blocked].
 */
internal class SyncKinds(
    private val sync: RemoteSync,
    private val files: MutableMap<String, SyncState.Synced>,
    private val scan: LocalScan,
    private val deletes: SyncDeletes,
) {
    /** What is in a machine folder: its files and the folders under it, or null when anything else is there too. */
    private class Tree(val files: List<String>, val folders: List<String>)

    /** Phone files not synced, as a file and a folder have the same name. */
    val blocked = mutableListOf<String>()

    /** Known files in a machine folder a blocked phone file would take the place of: left there. */
    val spared = mutableSetOf<String>()

    /**
     * A known file deleted on the phone, with files to upload under a folder of its name now: it is deleted on the
     * machine before they go up. One that changed there stays, and the uploads under it are [blocked].
     */
    suspend fun fileToFolder(sends: List<SyncUpload.Plan>): List<SyncUpload.Plan> {
        val folders = sends.flatMap { RemoteNames.prefixes(it.path).dropLast(1) }.toSet()
        val inTheWay = files.keys.filter { it in folders && it !in scan.files }
        if (inTheWay.isEmpty()) return sends
        val stuck = inTheWay.toSet() - deletes.delete(inTheWay)
        val (out, go) = sends.partition { s -> RemoteNames.prefixes(s.path).any { it in stuck } }
        blocked += out.map { it.path }
        return go
    }

    /**
     * Whether what the machine has under [alias], which phone file [path] can't go to, was cleared away for it: the
     * known file the phone replaced with a folder of another case (`Config` to `config/app.yml`), or the folder it
     * replaced with a file (`Lib/` to `lib`), as [fileToFolder] and [folderToFile] do for names spelled the same (#867).
     */
    suspend fun recased(path: String, alias: RemoteNames.Spelling.Alias): Boolean {
        val old = alias.actual
        return when {
            alias.asked != path -> old in files && old !in scan.files && old in deletes.delete(listOf(old))
            else -> path !in files && sync.fs.stat(sync.remote(old))?.folder == true && folderToFile(path, old)
        }
    }

    /**
     * A new phone file [path] where the machine has a folder ([old], the same name or one in another case): when the folder holds only known files that are unchanged
     * there and gone from the phone (and folders), they are deleted and the folders removed, bottom up; true, so the
     * file goes up expecting nothing there. Otherwise nothing in it is deleted, [path] is blocked and its known files
     * are [spared].
     */
    suspend fun folderToFile(path: String, old: String = path): Boolean {
        val tree = contents(old)
        val cleared = tree != null && deletes.delete(tree.files).containsAll(tree.files) && removeFolders(tree.folders + old)
        if (!cleared) {
            blocked += path
            spared += files.keys.filter { it.startsWith("$old/") }
        }
        return cleared
    }

    /** Everything under the machine's folder [path], level by level; null when something other than known files is in it. */
    private suspend fun contents(path: String): Tree? {
        val found = mutableListOf<String>()
        val folders = mutableListOf<String>()
        val queue = ArrayDeque(listOf(path))
        var clean = true
        while (clean && queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            val entries = sync.fs.list(sync.remote(dir))
            clean = entries != null
            for (e in entries.orEmpty()) {
                val at = "$dir/${e.name}"
                when {
                    !ordinary(at, e) -> clean = false
                    e.kind == RemoteEntry.Kind.DIR -> {
                        folders += at
                        queue += at
                    }
                    else -> found += at
                }
            }
        }
        return if (clean) Tree(found, folders) else null
    }

    /**
     * A folder the sync would walk, or a known file unchanged on the machine and gone from the phone. Not a link,
     * a file the state doesn't know, a changed one, a name the rules leave out, or a leftover `.locus-` file.
     */
    private fun ordinary(at: String, e: RemoteEntry): Boolean {
        val named = RemoteSync.isSafeName(e.name) && !e.name.startsWith(LOCUS_PREFIX) && sync.rules.skip(at, e.kind == RemoteEntry.Kind.DIR) == null
        val known = files[at]
        return named && when (e.kind) {
            RemoteEntry.Kind.DIR -> true
            RemoteEntry.Kind.FILE -> known != null && at !in scan.files && known.remoteSize == e.stat.size && known.remoteMtime == e.stat.mtime
            RemoteEntry.Kind.OTHER -> false
        }
    }

    /** Removes [folders], deepest first; false when one isn't empty (something was put there meanwhile). */
    private suspend fun removeFolders(folders: List<String>): Boolean =
        folders.sortedByDescending { it.count { c -> c == '/' } }.all { sync.fs.removeFolder(sync.remote(it)) }

    private companion object {
        const val LOCUS_PREFIX = ".locus-"
    }
}
