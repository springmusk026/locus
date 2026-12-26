package dev.locus.core.agent.tools

import dev.locus.core.model.FileTrees
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * How a trash folder (`<trash>/<id>/`) is laid out on disk: `payload` (the kept file or folder) and
 * `entry.json` (its [TrashEntry]). Kept apart from [Workspace] so the crash-safety rules live in one place.
 */
internal object TrashStore {
    const val PAYLOAD = "payload"
    const val META = "entry.json"
    private const val META_TMP = "entry.json.tmp"
    private const val PARTIAL_SUFFIX = ".partial"
    private const val MAX_SUFFIX = 0xffff
    private const val HEX = 16
    private val json = Json { ignoreUnknownKeys = true }

    /** A new entry id: `<millis>-<random hex>`. */
    fun newId(now: Long): String = "$now-${(0..MAX_SUFFIX).random().toString(HEX)}"

    fun encode(entry: TrashEntry): String = json.encodeToString(TrashEntry.serializer(), entry)

    /**
     * Writes [text] as [entryDir]'s `entry.json` atomically: to `entry.json.tmp` first, then renamed over
     * it, so a crash leaves the old file or the new one, never half of it.
     */
    fun writeMeta(entryDir: File, text: String) {
        val tmp = File(entryDir, META_TMP)
        try {
            // Synced before the rename, so a power cut can't leave an empty entry.json in its place.
            java.io.FileOutputStream(tmp).use { out -> out.write(text.toByteArray()); out.fd.sync() }
            Files.move(tmp.toPath(), File(entryDir, META).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.io.IOException) {
            tmp.delete()
            throw e
        }
    }

    /**
     * Moves [from] to [to]: a rename, else a copy and delete. The copy goes to `<to>.partial` first (the next free
     * name, where a file of the user's has that one) and is
     * renamed to [to] only once complete, so a copy cut off by a crash is never taken for the payload. A failed
     * copy leaves [from] as it was. A source only partly deleted afterwards is not an error: [to] is complete.
     */
    fun move(from: File, to: File, rename: (File, File) -> Boolean = File::renameTo) {
        if (rename(from, to)) return
        val partial = generateSequence(0) { it + 1 }.map { File(to.path + PARTIAL_SUFFIX + if (it == 0) "" else "-$it") }.first { !FileTrees.exists(it) }
        val before = Survey.of(from)
        try {
            FileTrees.copy(from, partial)
            before.requireSame(Survey.of(from), from.name)
            if (!partial.renameTo(to)) throw java.io.IOException("Couldn't finish moving ${from.name}.")
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            FileTrees.delete(partial)
            throw e
        }
        FileTrees.delete(from)
    }

    /** Whether [dir]'s `entry.json` is missing or unreadable, so [read] rebuilds its entry. */
    fun isRecovered(dir: File): Boolean = readSaved(dir) == null

    private fun readSaved(dir: File): TrashEntry? =
        runCatching { json.decodeFromString(TrashEntry.serializer(), File(dir, META).readText()) }.getOrNull()

    /**
     * The entry kept in [dir]. When `entry.json` is missing or unreadable (a crash, or an older app) but a
     * `payload` is there, one is rebuilt so the item can still be restored: the time comes from the id
     * (`<millis>-<random>`), and the path is `recovered/<id>`, a fresh place in the workspace. Null when there
     * is no payload: an entry written just before a delete that never happened (the file is still in place).
     */
    fun read(dir: File): TrashEntry? {
        val payload = File(dir, PAYLOAD)
        // NOFOLLOW: a trashed link whose target is gone is still a payload to restore.
        if (!Files.exists(payload.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val saved = readSaved(dir)
        return saved ?: payload.let {
            val trashedAt = dir.name.substringBefore('-').toLongOrNull() ?: it.lastModified()
            TrashEntry(dir.name, "recovered/${dir.name}", TrashEntry.Reason.DELETED, trashedAt, it.isDirectory)
        }
    }
}
