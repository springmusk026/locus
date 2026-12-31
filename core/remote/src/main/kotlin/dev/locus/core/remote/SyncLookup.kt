package dev.locus.core.data.remote

/**
 * What the machine has where one [SyncUp]'s new files would go (files the state doesn't know): the file already there,
 * and any name on the way it spells in another case (#870), which nothing on the phone hints at.
 *
 * A folder new to the state is looked at before the files in it. With nothing there, nothing can be under it either, so
 * one request answers for all of it. With something there, the folder above is listed once to see how it is spelled.
 * The folders in [vouched] hold a file both the state and the phone have, and aren't asked about.
 *
 * Up to [RemoteSync.STAT_ONE_BY_ONE] files are looked up so; more take one scan first, whose listings are used here.
 * What the scan leaves out (files over [RemoteSync.MAX_FILE], folders, links and other kinds, rule-skipped names) is
 * looked up one by one too, so both agree. A lookup that fails (anything but "no such file") throws: the sync stops
 * rather than upload over a file it couldn't see.
 */
internal class SyncLookup(private val sync: RemoteSync, private val vouched: Set<String>) {
    /** By path: the [files] (or folders) there, and those the machine has only under another spelling ([aliases]). */
    class Found(val files: Map<String, RemoteStat>, val aliases: Map<String, RemoteNames.Spelling.Alias>)

    /** Folders with nothing there (null) or spelled otherwise, and the folders in them. */
    private val closed = HashMap<String, RemoteNames.Spelling.Alias?>()

    suspend fun look(paths: List<String>): Found {
        val scan = if (paths.size > RemoteSync.STAT_ONE_BY_ONE) sync.scanRemote() else RemoteScan(emptyMap())
        // No folder on the machine yet: nothing is there.
        val listed = (if (paths.isEmpty()) null else scan.files) ?: return Found(emptyMap(), emptyMap())
        val names = RemoteNames(sync.fs, sync.remoteRoot, scan.listings)
        folders(paths, names)
        val (shut, open) = paths.partition { above(it) in closed }
        val (inScan, rest) = open.partition { it in listed }
        val single = stats(rest)
        val aliases = HashMap<String, RemoteNames.Spelling.Alias>()
        for (path in shut) closed[above(path)]?.let { aliases[path] = it }
        names.list(single.keys.map(::above))
        for (path in single.keys) (names.last(path) as? RemoteNames.Spelling.Alias)?.let { aliases[path] = it }
        return Found(inScan.associateWith { listed.getValue(it) } + single, aliases)
    }

    /** Fills [closed] from the folders of [paths], level by level from the top. */
    private suspend fun folders(paths: List<String>, names: RemoteNames) {
        val unknown = paths.flatMap { RemoteNames.prefixes(it).dropLast(1) }.distinct().filter { it !in vouched }
        for ((_, level) in unknown.groupBy { p -> p.count { it == '/' } }.toSortedMap()) {
            val (shut, open) = level.partition { above(it) in closed }
            for (folder in shut) closed[folder] = closed[above(folder)]
            val ask = open.filterNot(names::seen)
            val there = stats(ask)
            names.list(there.keys.map(::above))
            for (folder in ask) if (folder in there) otherwise(folder, names)?.let { closed[folder] = it } else closed[folder] = null
        }
    }

    /**
     * Null when [folder], which a stat finds, is listed so. One listed under no name of the same fold is still another's
     * (a disk may take names as equal in ways [RemoteNames.fold] doesn't know), so it counts as an alias as well.
     */
    private suspend fun otherwise(folder: String, names: RemoteNames): RemoteNames.Spelling.Alias? = when (val s = names.last(folder)) {
        is RemoteNames.Spelling.Alias -> s
        RemoteNames.Spelling.Exact -> null
        RemoteNames.Spelling.Missing -> RemoteNames.Spelling.Alias(folder, folder)
    }

    private suspend fun stats(paths: List<String>): Map<String, RemoteStat> {
        val found = java.util.concurrent.ConcurrentHashMap<String, RemoteStat>()
        SftpTransfer.forEachConcurrent(paths, SftpTransfer.PARALLEL_REQUESTS) { path -> sync.fs.stat(sync.remote(path))?.let { found[path] = it } }
        return found
    }

    private fun above(path: String) = path.substringBeforeLast('/', "")
}
