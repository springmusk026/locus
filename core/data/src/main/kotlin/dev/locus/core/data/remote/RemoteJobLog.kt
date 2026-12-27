package dev.locus.core.data.remote

import java.io.File
import java.io.IOException

/**
 * The log of one followed job (docs/design/remote-execution.md, "Following a job"): its start and end in memory, all of
 * it (up to [MAX_SAVED]) in [spool].
 *
 * What's kept in memory runs [MARGIN] past what's shown on each side of a cut, and [shown] scrubs before it cuts, so a
 * secret is always whole when the scrubber sees it.
 */
internal class RemoteJobLog(private val spool: File, private val clock: () -> Long = System::currentTimeMillis) {
    private var offset = 0L
    private val head = StringBuilder()
    private val tail = StringBuilder()
    private val text = Utf8Pieces()
    private val out = spool.outputStream().buffered()

    /** Some of the middle isn't in memory: [head] and [tail] each end in a cut. */
    private var gap = false

    /** [spool] ends before the log does. */
    var capped = false
        private set

    /** What the model reads: [text] is all of it, or with [cut] its start and end. */
    class Shown(val text: String, val cut: Boolean)

    /**
     * Reads what the log at [path] has gained, up to its size now, so a job that keeps writing never holds the caller
     * here. Past [deadline] (once the start that [shown] needs is read), and past what [spool] takes, only the last
     * [CHUNK] of it. [ended]: the job is over, no more comes.
     */
    suspend fun pull(fs: RemoteFs, path: String, deadline: Long, ended: Boolean) {
        val size = fs.stat(path)?.size ?: 0
        while (offset < size) {
            val enough = offset >= MAX_SAVED || (head.length >= KEPT && clock() >= deadline)
            if (enough && size - offset > CHUNK) skipTo(size - CHUNK)
            val bytes = fs.readFrom(path, offset, minOf(CHUNK, size - offset).toInt())
            if (bytes.isEmpty()) break
            offset += bytes.size
            save(bytes)
            append(text.next(bytes))
        }
        if (ended) append(text.rest())
    }

    private fun skipTo(start: Long) {
        offset = start
        gap = true
        capped = true
        text.skipped()
    }

    private fun save(bytes: ByteArray) {
        if (offset > MAX_SAVED) capped = true
        if (!capped) out.write(bytes)
    }

    private fun append(s: String) {
        val room = if (gap) 0 else (KEPT - head.length).coerceIn(0, s.length)
        head.append(s, 0, room)
        tail.append(s, room, s.length)
        if (tail.length > KEPT) {
            gap = true
            tail.delete(0, tail.length - KEPT)
        }
    }

    /** The log for the model: [scrub]bed, then cut to its first and last [HALF] characters when it's longer. */
    fun shown(scrub: (String) -> String): Shown {
        if (gap) {
            // A secret cut by the gap leaves a piece within the margin next to it, which goes.
            return Shown(joined(scrub(head.toString()).dropLast(MARGIN).take(HALF), scrub(tail.toString()).drop(MARGIN).takeLast(HALF)), cut = true)
        }
        val all = scrub("$head$tail")
        return if (all.length <= HALF * 2) Shown(all, cut = false) else Shown(joined(all.take(HALF), all.takeLast(HALF)), cut = true)
    }

    private fun joined(start: String, end: String) = "$start\n…[output truncated]…\n$end"

    /** Everything in [spool], [scrub]bed; null when it can't be read, as after the cache was cleared. */
    fun spooled(scrub: (String) -> String): String? {
        val all = try {
            out.flush()
            scrub(spool.readText())
        } catch (_: IOException) {
            return null
        }
        return if (capped) all.dropLast(MARGIN) else all
    }

    fun close() {
        runCatching { out.close() }
        spool.delete()
    }

    companion object {
        /** Read at a time, and the last part read when the rest is skipped: always more than [KEPT] characters. */
        const val CHUNK = 256L * 1024

        /** Shown of each end of a long log. */
        const val HALF = 15_000

        /** Longer than a secret: keys, certificates and token sets are a few thousand characters. */
        const val MARGIN = 16 * 1024
        private const val KEPT = HALF + MARGIN
        const val MAX_SAVED = 8L * 1024 * 1024
    }
}

/** UTF-8 text that arrives in pieces cut anywhere: a character split between two pieces is given whole, with the second. */
internal class Utf8Pieces {
    private var held = ByteArray(0)
    private var midway = false

    fun next(bytes: ByteArray): String {
        // After a skip the first bytes may be the end of a character whose start was left out.
        val from = if (midway) bytes.take(MAX_FOLLOWING).takeWhile { it.toInt() and 0xC0 == 0x80 }.size else 0
        midway = false
        val all = held + bytes.copyOfRange(from, bytes.size)
        val whole = all.size - unfinished(all)
        held = all.copyOfRange(whole, all.size)
        return String(all, 0, whole, Charsets.UTF_8)
    }

    /** What was held back for a next piece that isn't coming. */
    fun rest(): String = String(held, Charsets.UTF_8).also { held = ByteArray(0) }

    /** The next piece doesn't follow the last one. */
    fun skipped() {
        held = ByteArray(0)
        midway = true
    }

    /** How many bytes at the end of [bytes] start a character that needs more. */
    private fun unfinished(bytes: ByteArray): Int {
        for (back in 1..minOf(MAX_FOLLOWING, bytes.size)) {
            val b = bytes[bytes.size - back].toInt() and 0xFF
            val length = when {
                b and 0xC0 == 0x80 -> continue
                b >= 0xF0 -> 4
                b >= 0xE0 -> 3
                b >= 0xC0 -> 2
                else -> 1
            }
            return if (length > back) back else 0
        }
        return 0
    }

    private companion object {
        /** The most bytes that follow a character's first one. */
        const val MAX_FOLLOWING = 3
    }
}
