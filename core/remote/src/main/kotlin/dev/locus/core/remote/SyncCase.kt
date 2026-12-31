package dev.locus.core.data.remote

/**
 * What one [SyncUp] does about names that differ only in case (#832; docs/design/remote-execution.md, "Names that
 * differ only in case"). On a machine whose disk ignores case, `Foo.kt` and `foo.kt` are one file. "Suspects" are the
 * paths with a part spelled differently from another known or phone path's with the same fold; with none (the normal
 * case) nothing here asks the machine anything. A name only the machine spells otherwise is found by [SyncLookup].
 *
 * 1. [renames]: a known file or folder renamed on the phone in case only is renamed so on the machine.
 * 2. [blockAliases], [block]: a phone file the machine would store under another spelling isn't uploaded ([blocked]).
 * 3. [rounds]: two phone files differing only in case are never uploaded at once, as their part files would be one.
 * 4. [spared]: a known path such a file aliases to is never deleted for it.
 */
internal class SyncCase(
    private val sync: RemoteSync,
    private val journal: SyncJournal,
    private val files: MutableMap<String, SyncState.Synced>,
    private val scan: LocalScan,
) {
    private var names = fresh
    private var suspects = current
    private val renamer = SyncCaseRename(sync, journal)

    /** Phone files not synced, as the machine would store them under another spelling. */
    val blocked = mutableListOf<String>()

    /** Machine paths (relative) a [blocked] phone file aliases to: their known entries are left alone. */
    private val aliasedTo = mutableSetOf<String>()

    /**
     * Renames on the machine, one pair at a time from the top of each path, every known file or folder whose spelling
     * is gone from the phone while the phone has one other spelling of it in the same folder, when the machine has it
     * under the old spelling and ignores case. A pair that can't be done is tried once.
     */
    suspend fun renames() {
        if (suspects.isEmpty()) return
        val tried = mutableSetOf<Pair<String, String>>()
        var next = pairs().firstOrNull { it !in tried }
        while (next != null) {
            tried += next
            val (from, to) = next
            if (names.spell(to) == RemoteNames.Spelling.Alias(to, from)) {
                // Refused there: the entries stay, and [blockAliases] then names the phone's files and spares the machine's.
                if (renamer.rename(from, to)) renamer.moveEntries(files, from, to)
                journal.settled(to)
                names = fresh
            }
            next = pairs().firstOrNull { it !in tried }
        }
        suspects = current
    }

    /**
     * Blocks the phone's suspect files the machine spells otherwise, unless that is only what the phone turned into
     * another kind, which goes first ([SyncKinds.recased]); returns every phone path blocked.
     */
    suspend fun blockAliases(kinds: SyncKinds): Set<String> {
        for (path in scan.files.keys.filter { it in suspects }) {
            val alias = names.spell(path) as? RemoteNames.Spelling.Alias
            if (alias != null && kinds.recased(path, alias)) names = fresh
            blockIfAlias(path)
        }
        return blocked.toSet()
    }

    /** [plans] split so that no round has two paths with a part of the same fold spelled differently. */
    fun rounds(plans: List<SyncUpload.Plan>): List<List<SyncUpload.Plan>> {
        if (suspects.isEmpty()) return listOf(plans)
        val rounds = mutableListOf<Pair<MutableMap<String, String>, MutableList<SyncUpload.Plan>>>()
        for (plan in plans) {
            val parts = RemoteNames.prefixes(plan.path).map { RemoteNames.fold(it) to it }
            val fits = { seen: Map<String, String> -> parts.none { (fold, spelled) -> seen[fold]?.let { it != spelled } == true } }
            val round = rounds.firstOrNull { fits(it.first) } ?: (HashMap<String, String>() to mutableListOf<SyncUpload.Plan>()).also { rounds += it }
            round.first.putAll(parts)
            round.second += plan
        }
        return rounds.map { it.second }
    }

    /** A later round, looked at on the machine again: what an earlier round placed may now alias these. */
    suspend fun recheck(round: List<SyncUpload.Plan>): List<SyncUpload.Plan> {
        names = fresh
        return round.filterNot { it.path in suspects && blockIfAlias(it.path) }
    }

    /**
     * Of the known [paths], those a delete on the machine must not touch. One the machine now spells differently is
     * forgotten (another file's entry owns that file); one a blocked phone file, or a phone file too large to sync,
     * aliases to is left as it is.
     */
    suspend fun spared(paths: Collection<String>): Set<String> {
        if (suspects.isEmpty()) return emptySet()
        names = fresh
        val spared = mutableSetOf<String>()
        for (path in paths.filter { it !in scan.files }) {
            when {
                path in aliasedTo || tooLargeAlias(path) -> spared += path
                path in suspects && names.spell(path) is RemoteNames.Spelling.Alias -> {
                    forget(path)
                    spared += path
                }
            }
        }
        return spared
    }

    private suspend fun tooLargeAlias(path: String): Boolean = scan.tooLarge.any { large ->
        large != path && RemoteNames.fold(large) == RemoteNames.fold(path) && names.spell(large) is RemoteNames.Spelling.Alias
    }

    private suspend fun blockIfAlias(path: String): Boolean {
        val alias = names.spell(path) as? RemoteNames.Spelling.Alias
        if (alias != null) block(path, alias)
        return alias != null
    }

    /** Leaves phone file [path] out: the machine would store it as [alias]. */
    fun block(path: String, alias: RemoteNames.Spelling.Alias) {
        blocked += path
        // Never known under a name the machine doesn't have: it can't lead to a delete.
        if (files.containsKey(path)) forget(path)
        aliasedTo += alias.actual + path.removePrefix(alias.asked)
    }

    /** (old spelling, new spelling) for each known path gone from the phone that the phone has under another spelling. */
    private fun pairs(): List<Pair<String, String>> {
        val now = current
        val gone = { path: String ->
            RemoteSync.isSafeRelative(path) && path !in scan.files && path !in scan.tooLarge && !sync.rules.skipsAny(path)
        }
        return files.keys.filter { it in now && gone(it) }.mapNotNull(::pairOf).distinct()
    }

    /** The first part of [path] whose spelling is gone from the phone's folder, and the one other spelling there. */
    private fun pairOf(path: String): Pair<String, String>? {
        val from = RemoteNames.prefixes(path).firstOrNull { !PhoneNames.listed(sync, it) }
        val name = from?.let { PhoneNames.sibling(sync, it) }
        val to = name?.let { if ('/' in checkNotNull(from)) from.substringBeforeLast('/') + "/" + it else it }
        val fits = to != null && if (from == path) to in scan.files else sync.local(to)?.isDirectory == true
        return if (fits) checkNotNull(from) to checkNotNull(to) else null
    }

    /** The suspects among the known and phone paths as they are now. */
    private val current: Set<String> get() = RemoteNames.suspects(files.keys + scan.files.keys + scan.tooLarge)

    /** A new look at the machine's names, after something changed there. */
    private val fresh: RemoteNames get() = RemoteNames(sync.fs, sync.remoteRoot)

    private fun forget(path: String) {
        files.remove(path)
        journal.forgotten(path)
    }
}
