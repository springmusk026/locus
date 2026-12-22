package dev.locus.core.agent.integrations

import java.text.Normalizer
import java.util.Locale

/**
 * Outbound text as a reader that normalises it sees it, for [OutboundText]: each code point folded (NFKC, case
 * folded so `ß` is `ss`, NFKC again), ideographic full stops as `.`, default-ignorable code points dropped, and a named character reference
 * still in the text (`&name;`) as one opaque letter ([OPAQUE]), since a reader may decode it to any character. Every
 * char of the view knows the range of the text it came from ([start], [end]), so what is found in the view is changed
 * in the text. One code point may give several chars (`™` is `tm`, `⒈` is `1.`), and some give none.
 *
 * Which chars belong to a label is decided the other way round from listing host characters: every char does except
 * whitespace, control characters, `.`, and ASCII punctuation other than `-`, `_` and `~` ([labelChar]).
 */
internal class OutboundView private constructor(val text: String, private val chars: String, private val from: IntArray, private val to: IntArray) {
    val length: Int get() = chars.length

    operator fun get(i: Int): Char = chars[i]

    /** The view's code point at [i] (a pair of surrogates read as one). */
    fun codePointAt(i: Int): Int = chars.codePointAt(i)

    fun substring(start: Int, end: Int): String = chars.substring(start, end)

    /** The whole view as a string, for patterns read on it. */
    fun asString(): String = chars

    /** Where in the text the code point (or character reference) that view char [i] came from starts. */
    fun start(i: Int): Int = from[i]

    /** Where in the text the code point (or character reference) that view char [i] came from ends. */
    fun end(i: Int): Int = to[i]

    /** Whether view char [i] is a `.` written as one in the text, not a look-alike or part of a longer fold. */
    fun rawDot(i: Int): Boolean = chars[i] == '.' && to[i] - from[i] == 1 && text[from[i]] == '.'

    /**
     * Whether view char [i] came from a soft character: past plain ASCII, a bracket, quote, dash or sentence mark
     * ([OutboundLabels.endsLabel]). Soft chars are label chars for breaking a host, not for refusing to trust one.
     */
    fun soft(i: Int): Boolean = text.codePointAt(from[i]).let { it >= ASCII_END && OutboundLabels.endsLabel(it) }

    /**
     * Whether view char [i] is part of a word: a label character ([labelChar]), or anything but a dot that came from a
     * character past plain ASCII, which a reader that doesn't fold may take for one whatever it folds to (`;` U+037E).
     */
    fun inWord(i: Int): Boolean = chars[i] != '.' && (labelChar(chars[i]) || partOfLabel(text.codePointAt(from[i])))

    /** Whether the character right before [at] in the text is past plain ASCII and not a space: part of a label as written. */
    fun afterWritten(at: Int): Boolean = at > 0 && partOfLabel(text.codePointBefore(at))

    /**
     * Whether the text of view chars [start] until [end] holds anything past plain ASCII, invisible characters
     * included, or a character reference.
     */
    fun pastAscii(start: Int, end: Int): Boolean = (from[start] until to[end - 1]).any { text[it].code >= ASCII_END } ||
        (start until end).any { chars[it] == OPAQUE }

    companion object {
        /** What a named character reference left in the text reads as: a private-use code point, an unknown letter. */
        const val OPAQUE = '\uE000'
        private const val ASCII_END = 0x80
        private const val MAX_NAME = 32
        private const val ASCII_PUNCT_KEPT = "-_~"
        private val IGNORABLE = listOf(
            0xFE00..0xFE0F, 0xE0100..0xE01EF, 0x180B..0x180F, 0x034F..0x034F, 0x1806..0x1806, 0x115F..0x1160, 0x17B4..0x17B5, 0x3164..0x3164,
            0xFFA0..0xFFA0, 0x2065..0x2065, 0xFFF0..0xFFF8, 0xE0000..0xE0FFF,
        )

        fun of(text: String): OutboundView {
            val chars = StringBuilder(text.length)
            var from = IntArray(text.length + 1)
            var to = IntArray(text.length + 1)
            var i = 0
            while (i < text.length) {
                val ref = if (text[i] == '&') referenceEnd(text, i) else -1
                val cp = text.codePointAt(i)
                val end = if (ref > 0) ref else i + Character.charCount(cp)
                val folded = when {
                    ref > 0 -> OPAQUE.toString()
                    cp < ASCII_END -> cp.toChar().lowercaseChar().toString()
                    else -> fold(cp)
                }
                if (chars.length + folded.length > from.size) {
                    from = from.copyOf((chars.length + folded.length) * 2)
                    to = to.copyOf(from.size)
                }
                for (c in folded) {
                    from[chars.length] = i
                    to[chars.length] = end
                    chars.append(c)
                }
                i = end
            }
            return OutboundView(text, chars.toString(), from.copyOf(chars.length), to.copyOf(chars.length))
        }

        /** [s] as the view reads it, without character references: how a host found in it is checked as folded. */
        fun folded(s: String): String = buildString(s.length) {
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                append(if (cp < ASCII_END) cp.toChar().lowercaseChar().toString() else fold(cp))
                i += Character.charCount(cp)
            }
        }

        /** Whether view char [c] belongs to a label (see the class). */
        fun labelChar(c: Char): Boolean = when {
            c.code < ASCII_END -> c.isLetterOrDigit() || c in ASCII_PUNCT_KEPT
            else -> !Character.isWhitespace(c) && !Character.isSpaceChar(c) && !Character.isISOControl(c)
        }

        private fun partOfLabel(cp: Int) = cp >= ASCII_END && !Character.isWhitespace(cp) && !Character.isSpaceChar(cp)

        /** One non-ASCII code point folded (see the class). */
        private fun fold(cp: Int): String {
            if (ignorable(cp)) return ""
            val once = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFKC).lowercase(Locale.ROOT).uppercase(Locale.ROOT).lowercase(Locale.ROOT)
            val twice = Normalizer.normalize(once, Normalizer.Form.NFKC)
            return buildString(twice.length) {
                var i = 0
                while (i < twice.length) {
                    val c = twice.codePointAt(i)
                    when {
                        c == IDEOGRAPHIC_STOP || c == HALFWIDTH_STOP -> append('.')
                        !ignorable(c) -> appendCodePoint(c)
                    }
                    i += Character.charCount(c)
                }
            }
        }

        private const val IDEOGRAPHIC_STOP = 0x3002
        private const val HALFWIDTH_STOP = 0xFF61

        private fun ignorable(cp: Int) = Character.getType(cp) == Character.FORMAT.toInt() || IGNORABLE.any { cp in it }

        /** The end of a named character reference `&name;` at [at], or -1. */
        private fun referenceEnd(text: String, at: Int): Int {
            var i = at + 1
            if (i >= text.length || !text[i].isAsciiLetter()) return -1
            while (i < text.length && i - at <= MAX_NAME && text[i].isAsciiLetterOrDigit()) i++
            return if (i - at > 2 && text.getOrNull(i) == ';') i + 1 else -1
        }

        private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'

        private fun Char.isAsciiLetterOrDigit() = isAsciiLetter() || this in '0'..'9'
    }
}
