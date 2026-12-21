package dev.locus.core.agent.integrations

import dev.locus.core.agent.PublicSuffixes
import dev.locus.core.agent.Taint

/**
 * Dotted words [OutboundText] reads as file names and leaves as written (docs/design/reach-me-channels.md,
 * "Link-safe text"): `README.md`, `build.gradle.kts`, `src/app/notes.txt`. A word is one only when all of these hold:
 *
 * - its last label is a common file extension ([Taint.FILE_EXTENSIONS], the list the taint rules read file names by);
 * - nothing around it makes it part of an address: what comes before it back to a space is a plain path (letters,
 *   digits, `_`, `-`, single `/`), with no scheme, `//`, `@`, dot or other punctuation; nothing after it but sentence
 *   dots is `/`, `\`, `?`, `#`, `@` or a port; and its first label isn't `www`;
 * - when the extension is also a top-level domain (`md`, `py`, `zip`), it has only one dot, so no data can sit in a
 *   subdomain (`x.attacker.md` stays broken); with more dots, it is plain ASCII and no label after the first is a
 *   top-level domain, so no part of it ends where a host could (`build.gradle.kts` stays, `x.attacker.com.json`
 *   doesn't).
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

    /**
     * Whether the dotted word at [run] in [text] is a file name (see the class). [afterKept]: [text] starts right
     * after an address kept as written, so a word at its very start isn't known to stand on its own.
     */
    fun isFileName(text: String, run: IntRange, afterKept: Boolean): Boolean {
        val labels = text.substring(run).split('.')
        val named = labels.last().lowercase() in Taint.FILE_EXTENSIONS && !labels.first().equals("www", ignoreCase = true) &&
            (labels.size == 2 || labels.all { l -> l.all { it.code < ASCII_END } } && labels.drop(1).none(PublicSuffixes::isTopLevelDomain))
        return named && plainAfter(text, run.last + 1) && plainBefore(text, run.first, afterKept)
    }

    /** Whether what follows [end], past sentence dots, ends the word as prose: not a path, query, fragment, `@` or port. */
    private fun plainAfter(text: String, end: Int): Boolean {
        var i = end
        while (text.getOrNull(i) == '.') i++
        val next = text.getOrNull(i)
        val port = next == ':' && text.getOrNull(i + 1)?.let { it.isDigit() || it == '/' } == true
        return next == null || (next !in URL_AFTER && !port)
    }

    /** Whether what comes before [start], back to a space or prose punctuation, is a plain path or nothing. */
    private fun plainBefore(text: String, start: Int, afterKept: Boolean): Boolean {
        var i = start
        while (i > 0 && !text[i - 1].isWhitespace() && text[i - 1] !in STOPS) {
            val c = text[i - 1]
            val plain = c.isLetterOrDigit() || c in PATH
            if (!plain || text.startsWith("//", i - 2)) return false
            i--
        }
        return i > 0 || !afterKept
    }
}
