package dev.locus.core.ondevice.gguf

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * files/gguf/models.json on disk, kept through power loss (#588). A write goes to a temporary file that is synced
 * before it replaces the index, and the index it replaces is kept as models.json.bak. A read that can't parse the
 * index falls back to the backup instead of reading "no models", which would drop every model's source, tools
 * finding and crash flag, and lose them for good at the next write.
 */
internal class GgufIndexFile(private val index: File) {
    private val backup = File(index.parentFile, index.name + ".bak")
    private val tmp = File(index.parentFile, index.name + ".tmp")

    /** The index's entries; the backup's when the index is missing or damaged; empty when neither reads. */
    fun read(): List<JsonObject> = parse(index) ?: parse(backup) ?: emptyList()

    /** Replaces the index with [entries]. Throws [IOException] when it couldn't, leaving the old index (or its backup) in place. */
    fun write(entries: List<JsonObject>) {
        FileOutputStream(tmp).use { out ->
            out.write(JsonArray(entries).toString().toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        // Only an index that reads becomes the backup: a damaged one never replaces a good backup.
        if (parse(index) != null) move(index, backup)
        move(tmp, index)
    }

    private fun parse(file: File): List<JsonObject>? = if (!file.isFile) null else runCatching {
        (Json.parseToJsonElement(file.readText()) as JsonArray).mapNotNull { it as? JsonObject }
    }.getOrNull()

    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
