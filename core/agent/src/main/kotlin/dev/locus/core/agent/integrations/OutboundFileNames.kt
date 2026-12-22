package dev.locus.core.agent.integrations

import dev.locus.core.agent.Taint

/**
 * Dotted words [OutboundText] reads as file names and leaves as written (docs/design/reach-me-channels.md,
 * "Link-safe text"): `build.gradle.kts`, `src/app/notes.txt`, `../src/Main.kt:42`. A word is one only when no part of
 * it could be read as an address:
 *
 * - it is plain ASCII with no character reference in it, its last label is a common file extension ([Taint.FILE_EXTENSIONS], the list the taint rules
 *   read file names by), and its first label isn't `www`;
 * - no label after the first, the extension included, could end a host ([OutboundLabels.mayEndHost]): `README.md`
 *   and `main.py` are not file names here, since `md` and `py` are top-level domains;
 * - no four of its labels hold an IPv4 address ([OutboundLabels.ipv4At], with parts of any length);
 * - nothing around it makes it part of an address: what comes before it back to a space is a plain path (letters,
 *   digits, `_`, `-`, single `/`), which may start with `./` or `../` segments, with no scheme, `//`, `@`, other dot
 *   or other punctuation; and what follows it, past a line number (`:42`, `:42:7`) and sentence dots, isn't `/`,
 *   `\`, `?`, `#`, `@` or a port.
 *
 * It reads the text [OutboundText] checks, already normalised, so hidden characters can't change the answer.
 */
internal object OutboundFileNames {
    /** Characters a word starts after in prose, where the check of what comes before it stops. */
    private const val STOPS = "([{<>\"'`*~|,;!"

    /** Characters a plain path before the word may hold, besides letters and digits. */
    private const val PATH = "_-/"

    /** Past plain ASCII: a dotted name with other letters may hide a top-level domain in look-alikes, so it isn't one. */
    private const val ASCII_END = 0x80

    /** Characters after the word that would make it the host of an address. */
    private const val URL_AFTER = "/\\?#@"

    /** A line number, and a column, after a file name. */
    private val LINE = Regex(":[0-9]++(?::[0-9]++)?+")

    /** The `./` and `../` segments a path before the word may start with. */
    private val RELATIVE = Regex("(?:\\.\\.?/)++")

    /**
     * Whether the dotted word at [run] in [text] is a file name (see the class). [afterKept]: [text] starts right
     * after an address kept as written, so a word at its very start isn't known to stand on its own.
     */
    fun isFileName(text: CharSequence, run: IntRange, afterKept: Boolean): Boolean =
        named(text.subSequence(run.first, run.last + 1).split('.')) && plainAfter(text, run.last + 1) && plainBefore(text, run.first, afterKept)

    /** Whether [labels] make a name no part of which could be read as an address (see the class). */
    private fun named(labels: List<String>): Boolean =
        labels.all { l -> l.all { it.code < ASCII_END && it != '&' } } && labels.last().lowercase() in Taint.FILE_EXTENSIONS &&
            !labels.first().equals("www", ignoreCase = true) && labels.drop(1).none(OutboundLabels::mayEndHost) &&
            OutboundLabels.ipv4At(labels, OutboundLabels.ANY_DIGITS) < 0

    /**
     * Whether what follows [end], past a line number and sentence dots, ends the word as prose: not a path, query,
     * fragment, `@` or port.
     */
    private fun plainAfter(text: CharSequence, end: Int): Boolean {
        var i = LINE.matchAt(text, end)?.range?.last?.plus(1) ?: end
        while (text.getOrNull(i) == '.') i++
        val next = text.getOrNull(i)
        val port = next == ':' && text.getOrNull(i + 1)?.let { it.isDigit() || it == '/' } == true
        return next == null || (next !in URL_AFTER && !port)
    }

    /**
     * Whether what comes before [start], back to a space or prose punctuation, is nothing or a plain path, which may
     * start with `./` and `../` segments.
     */
    private fun plainBefore(text: CharSequence, start: Int, afterKept: Boolean): Boolean {
        var i = start
        while (i > 0 && pathChar(text, i - 1)) i--
        var from = i
        while (from > 0 && text[from - 1] in "./") from--
        // The walk over the path took the slash after the last segment's dots, so the segments end one further on.
        val relative = from == i || RELATIVE.matches(text.subSequence(from, i + 1))
        val alone = from == 0 || text[from - 1].isWhitespace() || text[from - 1] in STOPS
        return relative && alone && (from > 0 || !afterKept)
    }

    /** Whether [text]'s character at [at] belongs to a plain path: a letter, digit or one of [PATH], not a second `/`. */
    private fun pathChar(text: CharSequence, at: Int): Boolean {
        val c = text[at]
        return (c.isLetterOrDigit() || c in PATH) && !text.startsWith("//", at - 1)
    }
}
