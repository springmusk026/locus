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

    /** How many digits each part of an IPv4 address in a word may have. */
    val OCTET = 1..3

    /** Any number of digits: an IPv4 address read with no limit on its parts. */
    val ANY_DIGITS = 1..Int.MAX_VALUE

    /**
     * How much of [label], from its start, could be a top-level domain: its leading letters (with their combining
     * marks) when there are 2 to 63 of them, or its leading `xn--` name; 0 when none. Counted in code points, so
     * letters past the Basic Multilingual Plane count too; the result is in chars.
     */
    fun tldLength(label: String): Int {
        if (label.startsWith("xn--", ignoreCase = true)) {
            val length = label.takeWhile { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }.trimEnd('-').length
            return if (length in MIN_TLD..MAX_TLD) length else 0
        }
        var end = 0
        var count = 0
        while (end < label.length) {
            val cp = label.codePointAt(end)
            val mark = count > 0 && Character.getType(cp) in MARKS
            if (!mark && !Character.isLetter(cp) && cp != OutboundView.OPAQUE.code) break
            end += Character.charCount(cp)
            count++
        }
        return if (count in MIN_TLD..MAX_TLD) end else 0
    }

    /**
     * Whether [label], folded, could be a top-level domain: [tldLength] reads one at its start, or it starts with a
     * code point a reader may take for any letter (a combining mark, or one that is unassigned, private-use or a
     * lone surrogate, as a character reference left in the text reads, [OutboundView.OPAQUE]).
     */
    fun mayBeTld(label: String): Boolean = tldLength(label) > 0 || label.isNotEmpty() && unknown(label.codePointAt(0))

    /** Whether [folded] is letters and marks only, and not empty. */
    fun letters(folded: String): Boolean = folded.isNotEmpty() && folded.codePoints().allMatch { Character.isLetter(it) || Character.getType(it) in MARKS }

    /** Whether [cp] makes a label go on as a reader reads it: a letter (circled ones too), a digit, a `_` or one of the code points [mayBeTld] reads as one. */
    fun goesOn(cp: Int): Boolean = Character.isAlphabetic(cp) || Character.isDigit(cp) ||
        Character.getType(cp) == Character.CONNECTOR_PUNCTUATION.toInt() || unknown(cp)

    private fun unknown(cp: Int) = Character.getType(cp) in MARKS || Character.getType(cp) in UNKNOWN

    /**
     * Whether a host could end in [label]: it starts with `xn--`, or it or what [tldLength] reads at its start is a
     * top-level domain on the Public Suffix List (`com`, `com-backup`, `md`), or its letters up to where they change
     * between plain ASCII, other scripts and surrogate pairs, or up to a mark, are (`com查看`), since many linkifiers end a word there;
     * or a character reference left in the text is part of it, which may decode to any letter or to nothing.
     */
    fun mayEndHost(label: String): Boolean {
        val lead = tldLength(label)
        val letters = label.take(lead)
        // Every place a word may end in it: at a mark, and where the group of letters changes.
        val ends = (1..lead).filter { it == lead || Character.getType(letters[it]) in MARKS || group(letters[it]) != group(letters[it - 1]) }
        val unknown = OutboundView.OPAQUE in label
        return unknown || label.startsWith("xn--", ignoreCase = true) || PublicSuffixes.isTopLevelDomain(label) ||
            ends.any { PublicSuffixes.isTopLevelDomain(letters.take(it)) }
    }

    /** The letters [c] is grouped with where a word may end: plain ASCII, surrogate pairs, CJK, or its own script. */
    private fun group(c: Char): Any = when {
        c.code < ASCII_END -> 0
        c.isSurrogate() -> 1
        else -> Character.UnicodeScript.of(c.code).let { if (it in CJK) 2 else it }
    }

    /**
     * The index of the first of four labels in [labels] that hold an IPv4 address, or -1: the first ends in digits,
     * the two in the middle are digits, and the last starts with digits, each run of digits as long as [digits]
     * allows (`v1.203.0.113.7`, `a-10.0.0.1.mp3`).
     */
    fun ipv4At(labels: List<String>, digits: IntRange): Int = (0..labels.size - IPV4_PARTS).firstOrNull { i ->
        labels[i].takeLastWhile(::digit).length in digits &&
            labels.subList(i + 1, i + IPV4_PARTS - 1).all { it.length in digits && it.all(::digit) } &&
            labels[i + IPV4_PARTS - 1].takeWhile(::digit).length in digits
    } ?: -1

    /** A digit, or a character reference left in the text, which may decode to one. */
    private fun digit(c: Char) = c.isDigit() || c == OutboundView.OPAQUE

    /**
     * Whether a word at [at] in [text] goes on a label before it, as a linkifier may read it: after a `_` or `~`, or after any
     * character past plain ASCII but a space, a bracket, a quote, a dash or one of [PROSE] (a symbol such as `™` can be
     * part of a host name).
     */
    fun inLabel(text: String, at: Int): Boolean {
        val before = if (at > 0) text.codePointBefore(at) else ' '.code
        return if (before < ASCII_END) before == '_'.code || before == '~'.code else !endsLabel(before)
    }

    /** Whether [c], past plain ASCII, is a space, a bracket, a quote, a dash or one of [PROSE]. */
    fun endsLabel(c: Int): Boolean = Character.isWhitespace(c) || Character.isSpaceChar(c) ||
        Character.getType(c) in BOUNDARIES || c <= Char.MAX_VALUE.code && c.toChar() in PROSE

    private const val ASCII_END = 0x80

    /** CJK scripts, and the letters scripts share, such as the `ー` of `セール`. */
    private val CJK = setOf(
        Character.UnicodeScript.COMMON,
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL,
    )

    /** Sentence marks past plain ASCII that never belong to a host name: `、`, `。`, `…`, `•`, `¡`, `¿`. */
    private const val PROSE = "\u3001\u3002\u2026\u2022\u00A1\u00BF"

    /** Brackets, quotes and dashes. */
    private val BOUNDARIES = setOf(
        Character.START_PUNCTUATION, Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
        Character.DASH_PUNCTUATION,
    ).map { it.toInt() }.toSet()

    /** Code points a reader may read as any letter. */
    private val UNKNOWN = setOf(Character.UNASSIGNED, Character.PRIVATE_USE, Character.SURROGATE).map { it.toInt() }.toSet()

    /** Combining marks, which labels in many scripts carry. */
    private val MARKS = setOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK).map { it.toInt() }.toSet()
}
