package dev.locus.core.agent.integrations

import dev.locus.core.agent.PublicSuffixes

/**
 * How the labels of a dotted word read as parts of an address, the one reading [OutboundText] and [OutboundFileNames]
 * share (docs/design/reach-me-channels.md, "Link-safe text").
 */
internal object OutboundLabels {
    private const val MIN_TLD = 2
    private const val MAX_TLD = 63
    private const val IPV4_PARTS = 4

    /** Any number of digits: an IPv4 address read with no limit on its parts. */
    val ANY_DIGITS = 1..Int.MAX_VALUE

    /**
     * How much of [label], from its start, could be a top-level domain: its leading letters (with their combining
     * marks) when there are 2 to 63 of them, or its leading `xn--` name; 0 when none.
     */
    fun tldLength(label: String): Int {
        val length = when {
            label.startsWith("xn--", ignoreCase = true) ->
                label.takeWhile { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }.trimEnd('-').length
            label.firstOrNull()?.isLetter() == true -> label.takeWhile { it.isLetter() || Character.getType(it) in MARKS }.length
            else -> 0
        }
        return if (length in MIN_TLD..MAX_TLD) length else 0
    }

    /**
     * Whether a host could end in [label]: it starts with `xn--`, or it or what [tldLength] reads at its start is a
     * top-level domain on the Public Suffix List (`com`, `com-backup`, `md`).
     */
    fun mayEndHost(label: String): Boolean {
        val lead = tldLength(label)
        return label.startsWith("xn--", ignoreCase = true) || PublicSuffixes.isTopLevelDomain(label) ||
            lead > 0 && PublicSuffixes.isTopLevelDomain(label.take(lead))
    }

    /**
     * The index of the first of four labels in [labels] that hold an IPv4 address, or -1: the first ends in digits,
     * the two in the middle are digits, and the last starts with digits, each run of digits as long as [digits]
     * allows (`v1.203.0.113.7`, `a-10.0.0.1.mp3`).
     */
    fun ipv4At(labels: List<String>, digits: IntRange): Int = (0..labels.size - IPV4_PARTS).firstOrNull { i ->
        labels[i].takeLastWhile(Char::isDigit).length in digits &&
            labels.subList(i + 1, i + IPV4_PARTS - 1).all { it.length in digits && it.all(Char::isDigit) } &&
            labels[i + IPV4_PARTS - 1].takeWhile(Char::isDigit).length in digits
    } ?: -1

    /**
     * Whether a word at [at] in [text] goes on a label before it, as a linkifier may read it: after a `_`, or after any
     * character past plain ASCII but a space, a bracket, a quote, a dash or one of [PROSE] (a symbol such as `™` can be
     * part of a host name).
     */
    fun inLabel(text: String, at: Int): Boolean {
        val before = if (at > 0) text.codePointBefore(at) else ' '.code
        return if (before < ASCII_END) before == '_'.code else !endsLabel(before)
    }

    /** Whether [c], past plain ASCII, is a space, a bracket, a quote, a dash or one of [PROSE]. */
    private fun endsLabel(c: Int): Boolean = Character.isWhitespace(c) || Character.isSpaceChar(c) ||
        Character.getType(c) in BOUNDARIES || c <= Char.MAX_VALUE.code && c.toChar() in PROSE

    private const val ASCII_END = 0x80

    /** Sentence marks past plain ASCII that never belong to a host name: `、`, `。`, `…`, `•`, `¡`, `¿`. */
    private const val PROSE = "\u3001\u3002\u2026\u2022\u00A1\u00BF"

    /** Brackets, quotes and dashes. */
    private val BOUNDARIES = setOf(
        Character.START_PUNCTUATION, Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
        Character.DASH_PUNCTUATION,
    ).map { it.toInt() }.toSet()

    /** Combining marks, which labels in many scripts carry. */
    private val MARKS = setOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK).map { it.toInt() }.toSet()
}
