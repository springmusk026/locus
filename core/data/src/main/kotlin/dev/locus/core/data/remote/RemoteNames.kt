package dev.locus.core.data.remote

import java.text.Normalizer
import java.util.Collections
import java.util.Locale

/**
 * How a relative path is spelled on the machine, for paths whose names differ only in case (#832). A disk that
 * ignores case (macOS, Windows) finds `foo.kt` when asked for `Foo.kt`, so a stat alone can't tell two names apart.
 * This walks the path's parts and lists each folder: read only, per path, never a probe file, never the OS name.
 *
 * Each folder is listed once per instance; make a new one after anything changed there. [known] are listings just made
 * ([RemoteScan.listings]), used instead of asking again.
 */
internal class RemoteNames(private val fs: RemoteFs, private val root: String, known: Map<String, List<RemoteEntry>> = emptyMap()) {
    sealed interface Spelling {
        /** Every part is listed with exactly this spelling. */
        data object Exact : Spelling

        /** The folder lists [actual] where [asked] was asked for, and a stat of [asked] finds it: this disk ignores case. */
        data class Alias(val asked: String, val actual: String) : Spelling

        /** Not there (or a part on the way isn't a folder). */
        data object Missing : Spelling
    }

    private val listings = Collections.synchronizedMap(HashMap<String, List<RemoteEntry>?>(known))

    suspend fun spell(path: String): Spelling = walk(path.split('/'), 0)

    /** As [spell] for the last part of [path] only: the folders above it are taken as spelled right. */
    suspend fun last(path: String): Spelling {
        val parts = path.split('/')
        val entries = listing(path.substringBeforeLast('/', ""))
        return when {
            entries == null -> Spelling.Missing
            entries.any { it.name == parts.last() } -> Spelling.Exact
            else -> aliasOf(parts, parts.lastIndex, entries)
        }
    }

    /** Whether a listing already made has [path] with exactly this spelling; asks nothing. */
    fun seen(path: String): Boolean = listings[path.substringBeforeLast('/', "")]?.any { it.name == path.substringAfterLast('/') } == true

    /** Lists [folders] not listed yet, several at once. */
    suspend fun list(folders: Collection<String>) = SftpTransfer.forEachConcurrent(folders.distinct(), SftpTransfer.PARALLEL_REQUESTS) { listing(it) }

    private suspend fun walk(parts: List<String>, i: Int): Spelling {
        val entries = listing(parts.take(i).joinToString("/"))
        val exact = entries?.firstOrNull { it.name == parts[i] }
        return when {
            entries == null -> Spelling.Missing
            exact == null -> aliasOf(parts, i, entries)
            i == parts.lastIndex -> Spelling.Exact
            // Through a link too: listing it follows it, and one to a file lists nothing.
            exact.kind != RemoteEntry.Kind.FILE -> walk(parts, i + 1)
            else -> Spelling.Missing
        }
    }

    private suspend fun aliasOf(parts: List<String>, i: Int, entries: List<RemoteEntry>): Spelling {
        val asked = parts.take(i + 1).joinToString("/")
        val other = entries.firstOrNull { fold(it.name) == fold(parts[i]) }
        val found = other != null && fs.stat(remote(asked)) != null
        return if (found) Spelling.Alias(asked, (parts.take(i) + checkNotNull(other).name).joinToString("/")) else Spelling.Missing
    }

    private suspend fun listing(dir: String): List<RemoteEntry>? {
        if (!listings.containsKey(dir)) listings[dir] = fs.list(remote(dir))
        return listings[dir]
    }

    private fun remote(path: String) = if (path.isEmpty()) root else "$root/$path"

    companion object {
        /** What two names are the same as on a disk that ignores case. */
        fun fold(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFC).uppercase(Locale.ROOT).lowercase(Locale.ROOT)

        /** Every folder on the way to [paths]. */
        fun folders(paths: Collection<String>): Set<String> {
            val found = HashSet<String>()
            for (path in paths) {
                var folder = path.substringBeforeLast('/', "")
                while (folder.isNotEmpty() && found.add(folder)) folder = folder.substringBeforeLast('/', "")
            }
            return found
        }

        /** [path] and every folder above it, top first: `a`, `a/b`, `a/b/c.txt`. */
        fun prefixes(path: String): List<String> {
            val parts = path.split('/')
            return (1..parts.size).map { parts.take(it).joinToString("/") }
        }

        /**
         * Which of [paths] have a part spelled differently from another path's with the same [fold]: a folder or the
         * file itself. Worked out on the phone alone; with none (the normal case) the sync asks the machine nothing more.
         */
        fun suspects(paths: Collection<String>): Set<String> {
            val all = paths.toSet()
            val spellings = HashMap<String, MutableSet<String>>()
            val prefixes = all.associateWith(::prefixes)
            for (list in prefixes.values) for (p in list) spellings.getOrPut(fold(p)) { HashSet() } += p
            val colliding = spellings.values.filter { it.size > 1 }.flatten().toSet()
            return if (colliding.isEmpty()) emptySet() else all.filter { p -> prefixes.getValue(p).any { it in colliding } }.toSet()
        }
    }
}

/**
 * Names as the phone's folders list them. A phone folder that ignores case answers [java.io.File.exists] for any
 * spelling, so only a listing tells whether `Foo.kt` is really there.
 */
internal object PhoneNames {
    /** Whether the last part of [path] is listed by its folder on the phone with exactly this spelling. */
    fun listed(sync: RemoteSync, path: String): Boolean = names(sync, path)?.contains(path.substringAfterLast('/')) == true

    /** Whether every part of [path] is listed so on the phone. */
    fun spelled(sync: RemoteSync, path: String): Boolean = RemoteNames.prefixes(path).all { listed(sync, it) }

    /** The one other name in [path]'s folder on the phone with the same fold as its last part, or null. */
    fun sibling(sync: RemoteSync, path: String): String? {
        val name = path.substringAfterLast('/')
        val others = names(sync, path).orEmpty().filter { it != name && RemoteNames.fold(it) == RemoteNames.fold(name) }
        return others.singleOrNull()
    }

    private fun names(sync: RemoteSync, path: String): List<String>? = sync.local(path)?.parentFile?.list()?.toList()
}

/**
 * For a [SyncDown]: a known path missing from the machine's listing that the machine only renamed in case (`Foo.kt`
 * listed as `foo.kt`). On a disk that ignores case a stat still finds it, yet it is gone under the old name. Asks the
 * machine only when the listing has another path of the same fold.
 */
internal class DownNames(private val sync: RemoteSync, private val listed: Collection<String>, private val files: Map<String, SyncState.Synced>) {
    private val names by lazy { RemoteNames(sync.fs, sync.remoteRoot) }
    private val byFold by lazy { listed.groupBy { RemoteNames.fold(it) } }

    /** The listed path known [path] now goes by on the machine, agreed in the state; null when there is none. */
    suspend fun renamedTo(path: String): String? {
        val twin = byFold[RemoteNames.fold(path)]?.firstOrNull { it != path && files[it] != null }
        return if (twin != null && names.spell(path) is RemoteNames.Spelling.Alias) twin else null
    }
}
