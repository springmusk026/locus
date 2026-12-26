package dev.locus.core.agent.tools

import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * What Locus last wrote to files in connected folders, as length and SHA-256: some storage apps list an old size for a
 * while after a write, and this tells such a file from one that couldn't be read to its end. Kept in memory only.
 */
internal class OwnWrites {
    private class Written(val length: Long, val sha: ByteArray)

    private val files = object : LinkedHashMap<String, Written>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Written>) = size > MAX_FILES
    }

    /** [source], counted and hashed as it is read. */
    internal class Hashed(val source: InputStream) : DigestInputStream(source, MessageDigest.getInstance("SHA-256")) {
        var length = 0L
            private set

        override fun read(): Int = super.read().also { if (it >= 0) length++ }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) length += it }
    }

    /** The file [key] holds all that was read from [content]. */
    fun wrote(key: String, content: Hashed) = synchronized(files) { files[key] = Written(content.length, content.messageDigest.digest()) }

    /** Whether [copy] is what was last written to [key]. */
    fun holds(key: String, copy: File): Boolean {
        val written = synchronized(files) { files[key] }
        if (written == null || copy.length() != written.length) return false
        val sha = Hashed(copy.inputStream()).use { h ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (h.read(buffer) >= 0) Unit
            h.messageDigest.digest()
        }
        return sha.contentEquals(written.sha)
    }

    /** Drops what is known of [key] and everything below it. */
    fun forget(key: String) {
        synchronized(files) { files.keys.removeAll { it == key || it.startsWith("$key/") } }
    }

    /** [from], and everything below it, is at [to] now. */
    fun moved(from: String, to: String) = synchronized(files) {
        val found = files.filterKeys { it == from || it.startsWith("$from/") }
        files.keys.removeAll(found.keys)
        found.forEach { (key, written) -> files[to + key.removePrefix(from)] = written }
    }

    private companion object {
        const val MAX_FILES = 4_096
    }
}
