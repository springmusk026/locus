package dev.locus.core.data.acp

/**
 * An install's output as a terminal would leave it on screen, for the install sheet: colours and other
 * escapes removed, and a line rewritten with carriage returns (a progress counter) kept at its last state
 * rather than once per update. Each stream (stdout, stderr) has its own line in progress, so the two can't
 * cut into each other's lines. Only the last [maxLines] finished lines are kept.
 *
 * [keep] sees each finished line first: false leaves it out (the install script's step marks).
 */
class InstallLog(private val maxLines: Int = MAX_LINES, private val keep: (String) -> Boolean = { true }) {
    private val lines = ArrayDeque<String>()
    private val current = HashMap<Int, StringBuilder>()

    /** A carriage return was the last thing [stream] wrote: what comes next replaces the line, unless it's a line end. */
    private val returned = HashSet<Int>()

    @Synchronized
    fun feed(stream: Int, text: String) {
        val line = current.getOrPut(stream) { StringBuilder() }
        for (c in text) {
            when {
                c == '\n' -> {
                    returned -= stream
                    finish(line)
                }
                c == '\r' -> returned += stream
                else -> {
                    if (stream in returned) {
                        returned -= stream
                        line.setLength(0)
                    }
                    line.append(c)
                }
            }
        }
    }

    /** The end of the output: the lines in progress are finished as they stand. */
    @Synchronized
    fun close() {
        current.values.filter { it.isNotEmpty() }.forEach(::finish)
        returned.clear()
    }

    /** The output so far, newest line last; the lines still being written included. */
    @Synchronized
    fun text(): String = (lines + current.values.map { clean(it.toString()) }.filter { it.isNotBlank() }).joinToString("\n")

    private fun finish(line: StringBuilder) {
        val text = clean(line.toString())
        line.setLength(0)
        if (!keep(text)) return
        lines.addLast(text)
        while (lines.size > maxLines) lines.removeFirst()
    }

    private fun clean(s: String): String = s.replace(ESCAPES, "").trimEnd()

    companion object {
        /** Enough for any one install's output; the sheet shows its end and Show all shows these. */
        const val MAX_LINES = 400

        /** CSI (colours, cursor moves) and OSC sequences, and lone two-byte escapes. */
        private val ESCAPES = Regex("""\u001B\[[0-?]*[ -/]*[@-~]|\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)|\u001B[@-Z\\-_]""")
    }
}
