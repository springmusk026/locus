package dev.locus.core.agent.integrations

import java.text.Normalizer

/**
 * Outbound text the way a receiving app may read it, for [OutboundText]: HTML character references decoded, the
 * backslash of an escaped `.`, `:`, `/` or `@` inside a word dropped, invisible format characters and control
 * characters taken out, other spaces as plain ones, and fullwidth letters and digits, and look-alike dots, colons,
 * slashes and `@` between letters or digits, as their ASCII forms. The result is what is sent, so nothing hidden is left for an app to read differently.
 *
 * Prose is left alone where it can be: CJK punctuation between CJK text, and the joiners inside emoji sequences, stay.
 * A look-alike dot next to an ASCII label (`例子。com`, `evil。中国`) is a dot, since an address can mix scripts that
 * way; so is one between labels in other scripts before an `xn--` label or a top-level domain in another script
 * ([OutboundIdnDots]: `データ。コム`, `例子。中国/x`). Other look-alike dots between CJK text are prose and stay.
 * The steps repeat until nothing changes, so the result is already in this form; text still changing after the last
 * round has what reads as a character reference left in it replaced with U+FFFD, so it stays put too.
 */
internal object OutboundNormal {
    /**
     * `&#104;`, `&#x68;` (the `;` optional, as browsers read them) and `&name;`; and
     * the names browsers read without a `;` that can be part of an address.
     */
    private val ENTITY = Regex("&#(?:([0-9]{1,8}+)|[xX]([0-9A-Fa-f]{1,7}+));?|&([A-Za-z][A-Za-z0-9]{1,31}+);|&(shy|nbsp|ord[fm]|sup[123]|frac(?:12|14|34))")

    /** Named references to the characters that matter in an address, and the common ones. Others stay as written. */
    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00A0",
        "shy" to "\u00AD", "ordf" to "\u00AA", "ordm" to "\u00BA", "sup1" to "\u00B9", "sup2" to "\u00B2", "sup3" to "\u00B3",
        "frac12" to "\u00BD", "frac14" to "\u00BC", "frac34" to "\u00BE",
        "colon" to ":", "sol" to "/", "bsol" to "\\", "period" to ".", "comma" to ",", "semi" to ";", "quest" to "?",
        "excl" to "!", "num" to "#", "commat" to "@", "percnt" to "%", "equals" to "=", "plus" to "+", "ast" to "*",
        "midast" to "*", "lowbar" to "_", "hyphen" to "\u2010", "dash" to "\u2010", "lpar" to "(", "rpar" to ")",
        "lsqb" to "[", "lbrack" to "[", "rsqb" to "]", "rbrack" to "]", "lcub" to "{", "lbrace" to "{", "rcub" to "}",
        "rbrace" to "}", "verbar" to "|", "vert" to "|", "grave" to "`", "Hat" to "^", "dollar" to "$",
        "Tab" to "\t", "NewLine" to "\n",
    )

    /**
     * Backslashes escaping address punctuation, with characters that show nothing between them or not, but at the start of a
     * word, where they may be a path's, or after an ASCII mark no address goes on past, where they are code's or a path's
     * (`split("\\.")`, `\d+\.\d+`, `..\..\build`).
     */
    private val ESCAPE = Regex("(?<=[^\\\\\\s\\p{Z}\"'`()\\[\\]{}*+?.^$|,=<>!])\\\\++(?=[\\p{Mn}\\p{Cn}\\u1806]{0,8}[.:/@])")

    /** Invisible format characters that are always taken out, besides every other Unicode format character. */
    private val INVISIBLE = setOf(0x00AD, 0x180E, 0x034F, 0x115F, 0x1160, 0x3164, 0xFFA0)

    /** Joiners, kept only inside emoji sequences (between two non-ASCII symbols). */
    private val JOINERS = setOf(0x200C, 0x200D)

    private val EMOJI_TYPES = setOf(
        Character.OTHER_SYMBOL, Character.MODIFIER_SYMBOL, Character.MATH_SYMBOL, Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT,
    ).map { it.toInt() }.toSet()

    /** Control characters that stay: tab, line feed, vertical tab, form feed, carriage return. */
    private const val KEPT_CONTROLS = "\t\n\u000B\u000C\r"

    /** Space separators that stay as written; U+0085 (next line) becomes a plain space too. */
    private val KEPT_SPACES = setOf(0x20, 0xA0, 0x3000)
    private const val NEXT_LINE = 0x85

    /** Punctuation that shapes an address; a look-alike of one becomes it between letters or digits. */
    private const val LINK_PUNCT = ":/.@-[]"

    /** Ideographic full stops, read as dots in addresses. */
    private val IDEOGRAPHIC_DOTS = setOf(0x3002, 0xFF61)

    private val FULLWIDTH_DIGITS = 0xFF10..0xFF19
    private val FULLWIDTH_UPPER = 0xFF21..0xFF3A
    private val FULLWIDTH_LOWER = 0xFF41..0xFF5A
    private val FULLWIDTH = listOf(FULLWIDTH_DIGITS, FULLWIDTH_UPPER, FULLWIDTH_LOWER)
    private const val FULLWIDTH_OFFSET = 0xFEE0
    private const val ASCII_MAX = 0x7F
    private const val REPLACEMENT = 0xFFFD
    private const val REPLACEMENT_TEXT = "\uFFFD"

    /** Half of a surrogate pair: dropping a character between two halves could make a whole one. */
    private val HALF_PAIR = Regex("\\p{Cs}")
    private const val MAX_ROUNDS = 16

    /** The longest top-level domain in another script read after a look-alike dot, and what may follow one. */
    private const val MAX_IDN_TLD = 6
    private const val TLD_END = "/?#:"
    private const val HEX = 16

    private val CJK = setOf(
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL,
    )

    fun of(text: String): String {
        val (decoded, settled) = settle(HALF_PAIR.replace(text, REPLACEMENT_TEXT), ::decode)
        return if (settled) decoded else settle(decoded) { ENTITY.replace(it, REPLACEMENT_TEXT) }.first
    }

    /** [text] with [first] and the other steps repeated until nothing changes, and whether that happened in time. */
    private fun settle(text: String, first: (String) -> String): Pair<String, Boolean> {
        var current = text
        repeat(MAX_ROUNDS) {
            val next = mapForms(stripInvisible(ESCAPE.replace(first(current), "")))
            if (next == current) return current to true
            current = next
        }
        return current to false
    }

    private fun decode(text: String): String = ENTITY.replace(text) { m ->
        val (dec, hex, named) = m.destructured
        val name = named.ifEmpty { m.groupValues.last() }
        when {
            dec.isNotEmpty() -> codePoint(dec.toLong())
            hex.isNotEmpty() -> codePoint(hex.toLong(HEX))
            else -> NAMED[name] ?: m.value
        }
    }

    private fun codePoint(value: Long): String {
        val cp = if (value == 0L || value > Character.MAX_CODE_POINT || value.toInt() in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code) REPLACEMENT else value.toInt()
        return String(Character.toChars(cp))
    }

    /**
     * [text] without invisible characters and control characters (but tab, line breaks and form feed), with U+0085
     * and every space separator but U+0020, U+00A0 and U+3000 as a plain space, since some linkifiers read the others
     * as part of a label.
     */
    private fun stripInvisible(text: String): String {
        val cps = text.codePoints().toArray()
        val out = StringBuilder(text.length)
        // Where the last flag found ends: the tags before it are part of it.
        var flagEnd = 0
        cps.forEachIndexed { i, cp ->
            flagEnd = maxOf(flagEnd, i + OutboundFlags.lengthAt(cps, i))
            val invisible = cp in INVISIBLE || cp in JOINERS || Character.getType(cp) == Character.FORMAT.toInt()
            val inEmoji = i < flagEnd || cp in JOINERS && symbol(cps.getOrNull(i - 1)) && symbol(cps.getOrNull(i + 1))
            val control = Character.getType(cp) == Character.CONTROL.toInt() && cp.toChar() !in KEPT_CONTROLS
            val space = cp == NEXT_LINE || Character.getType(cp) == Character.SPACE_SEPARATOR.toInt() && cp !in KEPT_SPACES
            when {
                space -> out.append(' ')
                control -> Unit
                !invisible || inEmoji -> out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    /** A non-ASCII symbol that folds to itself (an emoji, or a mark, tag or joiner inside one), not punctuation an address may hold. */
    private fun symbol(cp: Int?): Boolean {
        val known = cp != null && cp > ASCII_MAX && Character.getType(cp) in EMOJI_TYPES
        return known && Character.toString(cp!!).let { Normalizer.isNormalized(it, Normalizer.Form.NFKC) }
    }

    private fun mapForms(text: String): String {
        val cps = text.codePoints().toArray()
        val out = StringBuilder(text.length)
        cps.forEachIndexed { i, cp ->
            val punct = punctForm(cp)
            when {
                cp in FULLWIDTH_DIGITS || cp in FULLWIDTH_UPPER || cp in FULLWIDTH_LOWER -> out.append((cp - FULLWIDTH_OFFSET).toChar())
                punct != null && linkish(cps.getOrNull(i - 1)) && linkish(cps.getOrNull(i + 1)) -> out.append(punct)
                punct == '.' && (besideAsciiLabel(cps, i) || OutboundIdnDots.joinsLabels(cps, i)) -> out.append(punct)
                else -> out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    /**
     * Whether the look-alike dot at [i] joins labels of an address: an ASCII letter right after it, or an ASCII label
     * (letters, digits and `-`, with a letter) right before it and a short word right after it that goes on into a path,
     * query, fragment or port, as a top-level domain in another script does. A number alone before it (`版本2。接下来`)
     * and an ASCII word ending a sentence (`我用了iPhone。很好`) are prose.
     */
    private fun besideAsciiLabel(cps: IntArray, i: Int): Boolean {
        val ascii = { cp: Int? ->
            val c = cp?.let { if (FULLWIDTH.any { range -> it in range }) it - FULLWIDTH_OFFSET else it }
            c?.takeIf { it <= ASCII_MAX }?.toChar()
        }
        var start = i
        while (start > 0 && ascii(cps[start - 1])?.let { it.isLetterOrDigit() || it == '-' } == true) start--
        val asciiAfter = ascii(cps.getOrNull(i + 1))?.isLetter() == true
        return asciiAfter || ((start until i).any { ascii(cps[it])?.isLetter() == true } && shortWordGoesOn(cps, i + 1))
    }

    /** Whether a word of 1 to [MAX_IDN_TLD] letters starts at [from] and is followed by a path, query, fragment or port. */
    private fun shortWordGoesOn(cps: IntArray, from: Int): Boolean {
        var end = from
        while (end < cps.size && end - from <= MAX_IDN_TLD && Character.isLetter(cps[end])) end++
        val next = cps.getOrNull(end)
        return end - from in 1..MAX_IDN_TLD && next != null && next < ASCII_MAX && next.toChar() in TLD_END
    }

    /** The address punctuation a non-ASCII look-alike stands for (by compatibility decomposition), or null. */
    private fun punctForm(cp: Int): Char? = when {
        cp <= ASCII_MAX -> null
        cp in IDEOGRAPHIC_DOTS -> '.'
        else -> Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFKC).singleOrNull()?.takeIf { it in LINK_PUNCT }
    }

    /** A letter or digit (not CJK, whose prose punctuation stays) or address punctuation, as its ASCII form if it has one. */
    private fun linkish(cp: Int?): Boolean = when {
        cp == null -> false
        cp in FULLWIDTH_DIGITS || cp in FULLWIDTH_UPPER || cp in FULLWIDTH_LOWER -> true
        punctForm(cp) != null || (cp <= ASCII_MAX && cp.toChar() in LINK_PUNCT) -> true
        else -> Character.isLetterOrDigit(cp) && Character.UnicodeScript.of(cp) !in CJK
    }
}
