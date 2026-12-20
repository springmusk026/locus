package dev.locus.core.agent.integrations

import java.text.Normalizer

/**
 * Outbound text the way a receiving app may read it, for [OutboundText]: HTML character references decoded, the
 * backslash of an escaped `.`, `:`, `/` or `@` inside a word dropped, invisible format characters taken out, and
 * fullwidth letters and digits, and look-alike dots, colons, slashes and `@` between letters or digits, as their ASCII
 * forms. The result is what is sent, so nothing hidden is left for an app to read differently.
 *
 * Prose is left alone where it can be: CJK punctuation next to CJK text, and the joiners inside emoji sequences, stay.
 * The steps repeat until nothing changes, so the result is already in this form.
 */
internal object OutboundNormal {
    /** `&#104;`, `&#x68;` (the `;` optional, as browsers read them) and `&name;`. */
    private val ENTITY = Regex("&#(?:([0-9]{1,8})|[xX]([0-9A-Fa-f]{1,7}));?|&([A-Za-z][A-Za-z0-9]{1,31});")

    /** Named references to the characters that matter in an address, and the common ones. Others stay as written. */
    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00A0",
        "colon" to ":", "sol" to "/", "bsol" to "\\", "period" to ".", "comma" to ",", "semi" to ";", "quest" to "?",
        "excl" to "!", "num" to "#", "commat" to "@", "percnt" to "%", "equals" to "=", "plus" to "+", "ast" to "*",
        "midast" to "*", "lowbar" to "_", "hyphen" to "\u2010", "dash" to "\u2010", "lpar" to "(", "rpar" to ")",
        "lsqb" to "[", "lbrack" to "[", "rsqb" to "]", "rbrack" to "]", "lcub" to "{", "lbrace" to "{", "rcub" to "}",
        "rbrace" to "}", "verbar" to "|", "vert" to "|", "grave" to "`", "Hat" to "^", "dollar" to "$",
        "Tab" to "\t", "NewLine" to "\n",
    )

    /** A backslash escaping address punctuation right after a letter or digit. */
    private val ESCAPE = Regex("(?<=[\\p{L}\\p{N}\\p{M}_-])\\\\+(?=[.:/@])")

    /** Invisible format characters that are always taken out, besides every other Unicode format character. */
    private val INVISIBLE = setOf(0x00AD, 0x180E, 0x034F, 0x115F, 0x1160, 0x3164, 0xFFA0)

    /** Joiners and tag characters, kept only inside emoji sequences (between two non-ASCII symbols). */
    private val JOINERS = setOf(0x200C, 0x200D)
    private val TAGS = 0xE0020..0xE007F

    /** Punctuation that shapes an address; a look-alike of one becomes it between letters or digits. */
    private const val LINK_PUNCT = ":/.@-[]"

    /** Ideographic full stops, read as dots in addresses. */
    private val IDEOGRAPHIC_DOTS = setOf(0x3002, 0xFF61)

    private val FULLWIDTH_DIGITS = 0xFF10..0xFF19
    private val FULLWIDTH_UPPER = 0xFF21..0xFF3A
    private val FULLWIDTH_LOWER = 0xFF41..0xFF5A
    private const val FULLWIDTH_OFFSET = 0xFEE0
    private const val ASCII_MAX = 0x7F
    private const val REPLACEMENT = 0xFFFD
    private const val MAX_ROUNDS = 16
    private const val HEX = 16

    private val CJK = setOf(
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL,
    )

    fun of(text: String): String {
        var current = text
        repeat(MAX_ROUNDS) {
            val next = mapForms(stripInvisible(ESCAPE.replace(decode(current), "")))
            if (next == current) return current
            current = next
        }
        return current
    }

    private fun decode(text: String): String = ENTITY.replace(text) { m ->
        val (dec, hex, name) = m.destructured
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

    private fun stripInvisible(text: String): String {
        val cps = text.codePoints().toArray()
        val out = StringBuilder(text.length)
        cps.forEachIndexed { i, cp ->
            val invisible = cp in INVISIBLE || cp in JOINERS || cp in TAGS || Character.getType(cp) == Character.FORMAT.toInt()
            val inEmoji = (cp in JOINERS || cp in TAGS) && symbol(cps.getOrNull(i - 1)) && symbol(cps.getOrNull(i + 1))
            if (!invisible || inEmoji) out.appendCodePoint(cp)
        }
        return out.toString()
    }

    /** A non-ASCII code point that isn't a letter or digit (an emoji, or a tag or joiner inside one). */
    private fun symbol(cp: Int?) = cp != null && cp > ASCII_MAX && !Character.isLetterOrDigit(cp)

    private fun mapForms(text: String): String {
        val cps = text.codePoints().toArray()
        val out = StringBuilder(text.length)
        cps.forEachIndexed { i, cp ->
            val punct = punctForm(cp)
            when {
                cp in FULLWIDTH_DIGITS || cp in FULLWIDTH_UPPER || cp in FULLWIDTH_LOWER -> out.append((cp - FULLWIDTH_OFFSET).toChar())
                punct != null && linkish(cps.getOrNull(i - 1)) && linkish(cps.getOrNull(i + 1)) -> out.append(punct)
                else -> out.appendCodePoint(cp)
            }
        }
        return out.toString()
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
