package dev.locus.core.model

import java.net.IDN
import java.text.Normalizer

/** A host as it is shown: [text], and whether any of its labels was shown in its `xn--` form because it could pass for another ([lookAlike]). */
data class DisplayHost(val text: String, val lookAlike: Boolean)

/**
 * How a host is shown to the user, after Chromium's IDN display policy
 * (https://chromium.googlesource.com/chromium/src/+/main/docs/idn.md). Each label is decided on its own: one in
 * another script than Latin is shown in Unicode only when it passes every check below, else in its ASCII (`xn--`)
 * form, so a name like "аpple.com" written with a Cyrillic "а" can't read as apple.com. Labels written in ASCII are
 * shown as written.
 *
 * A label is shown in its ASCII form when:
 * - [IDN] can't convert it to ASCII and back (characters newer than its Unicode tables are allowed);
 * - it holds an invisible, format or control character, or starts with a combining mark;
 * - it mixes scripts beyond what Unicode's "Highly Restrictive" level allows (UTS 39): ignoring Common and Inherited
 *   characters, one script, or Latin with Han, Hiragana and Katakana, Latin with Han and Bopomofo, or Latin with Han
 *   and Hangul. Latin, Cyrillic and Greek never mix;
 * - it is all Cyrillic or all Greek under a top-level domain that isn't in that script ("яндекс.com", not
 *   "яндекс.рф"). Chromium does this only for labels made entirely of letters that look like Latin ones; treating
 *   every such label this way is a simpler and more careful stand-in, which also shows some real names in ASCII;
 * - it mixes digits of different number systems.
 *
 * java.net.IDN follows IDNA2003, which changes a few letters browsers keep (`ß` to `ss`, `ς` to `σ`, and drops the
 * zero-width joiners), so "faß.de" would read as "fass.de", another site. A label with one of these is checked as
 * written instead: shown as written when it passes, else in an `xn--` form encoded from it as written ([Punycode]).
 * The text shown is always a name for the real host.
 *
 * Only for showing: where a link goes and whether its host is trusted are still decided on the real host.
 * Pure Kotlin (java.net.IDN and Character.UnicodeScript), no state.
 */
object HostDisplay {
    private const val ASCII_MAX = 0x7F
    private const val DIGITS = 10
    private const val BYTE = 0xFF

    /** Label separators [IDN] reads as dots. */
    private val DOTS = charArrayOf('.', '\u3002', '\uFF0E', '\uFF61')

    /** Letters IDNA2003 changes but browsers keep (UTS 46 deviation characters). */
    private val DEVIATIONS = setOf('\u00DF', '\u03C2', '\u200C', '\u200D')

    /** Invisible characters that Unicode doesn't class as format characters. */
    private val INVISIBLE = setOf(0x00AD, 0x034F, 0x115F, 0x1160, 0x180E, 0x3164, 0xFFA0)

    private val IGNORED = setOf(Character.UnicodeScript.COMMON, Character.UnicodeScript.INHERITED)

    private val ALLOWED_MIXES = listOf(
        setOf(Character.UnicodeScript.LATIN, Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA),
        setOf(Character.UnicodeScript.LATIN, Character.UnicodeScript.HAN, Character.UnicodeScript.BOPOMOFO),
        setOf(Character.UnicodeScript.LATIN, Character.UnicodeScript.HAN, Character.UnicodeScript.HANGUL),
    )

    /** Scripts whose letters can spell a name that reads as Latin. */
    private val WHOLE_SCRIPT_CONFUSABLE = setOf(Character.UnicodeScript.CYRILLIC, Character.UnicodeScript.GREEK)

    private val MARKS = setOf(Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK).map { it.toInt() }.toSet()
    private val HIDDEN = setOf(Character.FORMAT, Character.CONTROL, Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR)
        .map { it.toInt() }.toSet()

    /** [host] (as [LocalNetwork.hostOf] gives it) as it is shown. An ASCII host, or an IP address, comes back as it is. */
    fun of(host: String): DisplayHost {
        if (host.all { it.code <= ASCII_MAX }) return DisplayHost(host, lookAlike = false)
        val labels = host.split(*DOTS)
        val tldScripts = labels.last().let { unicodeOf(it) ?: it }.let(::scriptsOf)
        var lookAlike = false
        val shown = labels.map { label ->
            if (label.all { it.code <= ASCII_MAX }) return@map label
            val written = Normalizer.normalize(label, Normalizer.Form.NFC).lowercase()
            if (written.any { it in DEVIATIONS }) {
                if (safe(written, tldScripts)) return@map written
                lookAlike = true
                return@map "xn--" + Punycode.encode(written)
            }
            val ascii = asciiOf(label)
            val unicode = ascii?.let(::unicodeOf)
            // Checked as written too: IDN drops some invisible characters on the way to ASCII.
            if (unicode != null && !hidden(label) && safe(unicode, tldScripts)) {
                unicode
            } else {
                lookAlike = true
                ascii ?: escaped(label)
            }
        }
        return DisplayHost(shown.joinToString("."), lookAlike)
    }

    private fun asciiOf(label: String): String? = runCatching { IDN.toASCII(label, IDN.ALLOW_UNASSIGNED) }.getOrNull()?.lowercase()?.takeIf { it.isNotEmpty() }

    private fun unicodeOf(ascii: String): String? = runCatching { IDN.toUnicode(ascii, IDN.ALLOW_UNASSIGNED) }.getOrNull()?.takeIf { it.isNotEmpty() }

    /** Whether [label], in Unicode, can be shown that way under a top-level domain in [tldScripts]. */
    private fun safe(label: String, tldScripts: Set<Character.UnicodeScript>): Boolean {
        val cps = label.codePoints().toArray()
        val scripts = scriptsOf(label)
        val mixed = scripts.size > 1 && ALLOWED_MIXES.none { it.containsAll(scripts) }
        val wholeScript = scripts.size == 1 && scripts.single() in WHOLE_SCRIPT_CONFUSABLE && tldScripts != scripts
        val digitSystems = cps.filter { Character.getType(it) == Character.DECIMAL_DIGIT_NUMBER.toInt() }
            .map { it - Character.digit(it, DIGITS) }.distinct().size
        return !hidden(label) && Character.getType(cps.first()) !in MARKS && !mixed && !wholeScript && digitSystems <= 1
    }

    /** Whether [label] holds an invisible, format, control or space character. */
    private fun hidden(label: String): Boolean = label.codePoints().anyMatch { it in INVISIBLE || Character.getType(it) in HIDDEN }

    private fun scriptsOf(label: String): Set<Character.UnicodeScript> =
        label.codePoints().toArray().map { Character.UnicodeScript.of(it) }.filterNot { it in IGNORED }.toSet()

    /** A label [IDN] can't convert, in an ASCII form that can't be misread: its UTF-8 bytes percent-encoded. */
    private fun escaped(label: String): String = buildString {
        label.toByteArray(Charsets.UTF_8).forEach { b ->
            val c = b.toInt() and BYTE
            if (c <= ASCII_MAX && (c.toChar().isLetterOrDigit() || c.toChar() == '-')) append(c.toChar()) else append("%%%02X".format(c))
        }
    }
}
