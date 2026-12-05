package dev.locus.core.agent.tools

import java.io.File

/**
 * The files the composer's `@` list searches (docs/design/saved-prompts.md, "@ mentions"): every file
 * in the chat's folder (the project's in a project chat, else the workspace), walked as find_files
 * walks it ([CodeFiles.walk]: no dependency, build or `.gitignore`d folders, no links). Paths are as
 * the agent's file tools name them, relative to that folder. Only names are read, never contents.
 *
 * The walk is capped, so a huge tree can't hold the list: it stops after [MAX_FILES] files or after
 * looking at [MAX_ENTRIES] files and folders, and [Listing.capped] says so.
 */
object FileMentions {
    const val MAX_FILES = 5_000
    const val MAX_ENTRIES = 20_000

    /** The files found, most recently changed first, and whether the walk stopped at a cap. */
    data class Listing(val paths: List<String>, val capped: Boolean)

    /** Lists [ws]'s current root; call it on a background thread, inside the chat's `ChatScope`. */
    fun list(ws: Workspace, maxFiles: Int = MAX_FILES, maxEntries: Int = MAX_ENTRIES): Listing {
        val root = ws.root
        if (!root.isDirectory) return Listing(emptyList(), capped = false)
        var seen = 0
        val files = CodeFiles.walk(ws, root, visit = { ++seen <= maxEntries })
            .take(maxFiles + 1)
            .toList()
        val capped = files.size > maxFiles || seen > maxEntries
        val paths = files.take(maxFiles)
            .map { it to it.lastModified() }
            .sortedWith(compareByDescending<Pair<File, Long>> { it.second }.thenBy { it.first.path })
            .map { ws.relative(it.first).replace(File.separatorChar, '/') }
        return Listing(paths, capped)
    }
}
