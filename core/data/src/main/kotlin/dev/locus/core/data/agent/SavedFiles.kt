package dev.locus.core.data.agent

import java.io.File
import java.io.IOException

/** Tries for one read: a file being replaced, or a busy disk, can fail one for an instant. */
private const val READ_TRIES = 3

/**
 * A small saved file's text, null when there is none. Throws when the file is there but can't be read, after a few
 * tries: that says nothing about what's in it, so the caller leaves it in place. Only text that was read and makes no
 * sense is a broken file, to be set aside. [read] is replaced in tests.
 */
internal fun readSavedFile(file: File, read: (File) -> String = { it.readText() }): String? {
    var failed: IOException? = null
    repeat(READ_TRIES) {
        if (!file.isFile) return@repeat
        try {
            return read(file)
        } catch (e: IOException) {
            failed = e
        }
    }
    return if (file.isFile) throw failed ?: IOException("${file.name} couldn't be read") else null
}
