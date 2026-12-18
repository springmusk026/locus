package dev.locus.core.data.acp

/**
 * A terminal's output, kept to its last [limit] UTF-8 bytes and cut from the start at a whole character, as the
 * spec asks ([ExternalTerminals]). Once full, every read cuts a little from the start: the cut part is only skipped
 * ([start]) and deleted in one go once it's as long as what's kept, so a full terminal doesn't move its whole
 * output on every read. Not thread-safe: [ExternalTerminals] holds the terminal's lock around it.
 */
internal class TerminalOutput(private val limit: Int) {
    private val out = StringBuilder()

    /** Where the kept output starts in [out]; what's before it has been cut. */
    private var start = 0

    /** UTF-8 bytes from [start] on. */
    private var bytes = 0

    /** Something was cut. */
    var truncated = false
        private set

    fun append(text: String) {
        out.append(text)
        bytes += utf8Bytes(text, 0, text.length)
        if (bytes <= limit) return
        // Whole characters only: a surrogate pair goes as one.
        while (bytes > limit && start < out.length) {
            val step = if (Character.isHighSurrogate(out[start]) && start + 1 < out.length) 2 else 1
            bytes -= utf8Bytes(out, start, start + step)
            start += step
        }
        truncated = true
        if (start * 2 >= out.length) {
            out.delete(0, start)
            start = 0
        }
    }

    /** What's kept. */
    fun text(): String = out.substring(start)

    companion object {
        private const val ONE_BYTE = 0x80
        private const val TWO_BYTES = 0x800
        private const val PAIR_BYTES = 4
        private const val THREE_BYTES = 3

        /**
         * How many bytes [s] from [from] to [to] takes in UTF-8, counted as Java's encoder writes it (a surrogate
         * without its pair as one `?`), without encoding it.
         */
        fun utf8Bytes(s: CharSequence, from: Int, to: Int): Int {
            var n = 0
            var i = from
            while (i < to) {
                val c = s[i]
                val pair = Character.isHighSurrogate(c) && i + 1 < to && Character.isLowSurrogate(s[i + 1])
                n += when {
                    c.code < ONE_BYTE -> 1
                    c.code < TWO_BYTES -> 2
                    pair -> PAIR_BYTES
                    Character.isSurrogate(c) -> 1
                    else -> THREE_BYTES
                }
                i += if (pair) 2 else 1
            }
            return n
        }
    }
}
