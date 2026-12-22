package dev.locus.core.agent.home

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Writes [text] to [file] whole or not at all: a temporary file beside it, then renamed over it, so a reader (a new
 * chat's prompt, another save) never sees half of it and a crash or a full disk leaves the old version (#566, #744).
 * The temporary name starts with a dot and doesn't end in `.md` or `.json`, so it's never taken for a note, a
 * connector or a persona file. It's deleted when the write fails.
 */
internal fun writeAtomically(file: File, text: String) = writeAtomically(file, text.toByteArray())

/** [writeAtomically] for bytes (a file bundled with an imported skill). */
internal fun writeAtomically(file: File, bytes: ByteArray) {
    val tmp = File(file.absoluteFile.parentFile, ".${file.name}.tmp")
    try {
        tmp.writeBytes(bytes)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (e: java.io.IOException) {
        tmp.delete()
        throw e
    }
}
