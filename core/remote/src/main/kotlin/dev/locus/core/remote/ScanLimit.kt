package dev.locus.core.data.remote

import dev.locus.core.agent.ToolException

/**
 * How much of a machine's folder one scan ([RemoteSync.scanRemote]) takes in: the listing is kept in memory. A project
 * larger than a phone can sync stops with an error that says what to do.
 */
internal class ScanLimit(private val root: String) {
    private var entries = 0
    private var letters = 0L

    /** Counts [listed], the entries of the project's folder [prefix] (with a trailing `/`, or empty for the project itself). */
    fun add(prefix: String, listed: List<RemoteEntry>) {
        if (prefix.length > MAX_PATH) refuse("has folders inside folders for more than $MAX_PATH characters")
        entries += listed.size
        letters += listed.sumOf { prefix.length + it.name.length.toLong() }
        if (entries > MAX_ENTRIES || letters > MAX_LETTERS) refuse("holds too much to sync (over $MAX_ENTRIES files and folders, or very long names)")
    }

    private fun refuse(why: String): Nothing =
        throw ToolException("$root $why. Name the folders that don't need to be copied in ${SyncRules.IGNORE_FILE}, or link a smaller folder.")

    companion object {
        /** Linux's own limit for a path (PATH_MAX). */
        const val MAX_PATH = 4096
        const val MAX_ENTRIES = 200_000

        /** All paths together: [MAX_ENTRIES] paths of 80 characters. */
        const val MAX_LETTERS = 16_000_000L
    }
}
