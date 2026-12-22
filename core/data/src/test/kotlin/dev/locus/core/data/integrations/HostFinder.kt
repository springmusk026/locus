package dev.locus.core.data.integrations

import java.net.IDN
import java.text.Normalizer
import java.util.Locale

/**
 * The tests' own reader of link-safe text (docs/design/reach-me-channels.md, "Link-safe text"), sharing no code with
 * the sanitiser. It is more eager than any real app: it reads the text as written, with Unicode compatibility forms
 * mapped, with invisible characters dropped as well, with each label mapped by [IDN], and as plain ASCII cut at every
 * other character. In every reading a host may hold any
 * character but a space or an ASCII mark outside `-_~`, and may end wherever the letters of a top-level domain do.
 */
internal class HostFinder(private val trusted: Set<String>) {
    /** What [text] still holds that isn't on a trusted host: hosts, IPv4 addresses and schemes; empty when it is safe. */
    fun find(text: String): List<String> = readings(text).flatMap { read ->
        val rest = withoutTrusted(read)
        words(rest).flatMap { it.split(EMPTY_LABEL) }.flatMap(::hosts) + SCHEME.findAll(rest).map { "scheme ${it.value}" }
    }.distinct()

    private fun readings(text: String): Set<String> {
        val decoded = REFERENCE.replace(text) { m ->
            val value = m.groupValues[1].toIntOrNull() ?: m.groupValues[2].toIntOrNull(HEX)
            value?.takeIf(Character::isValidCodePoint)?.let(Character::toString) ?: m.value
        }.replace(NAME) { m -> NAMES[m.value.trim('&', ';')] ?: m.value }
        val visible = buildString { decoded.codePoints().filter { !invisible(it) }.forEach(::appendCodePoint) }
        return setOf(text, compat(text), compat(decoded), compat(visible), compat(visible.replace(ESCAPE, "")), text.replace(PAST_ASCII, " "))
    }

    private fun compat(text: String) = Normalizer.normalize(Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT), Normalizer.Form.NFKC)

    /** [text] with each address on a trusted host taken out, up to where the strictest linkifier ends its path. */
    private fun withoutTrusted(text: String): String = without(without(text, WEB), BARE)

    private fun without(text: String, address: Regex): String {
        val out = StringBuilder()
        var at = 0
        // After an address that isn't trusted the search goes on at its path, which may hold others.
        var match = address.find(text)
        while (match != null) {
            val m = match
            var search = m.groups[2]!!.range.last + 1
            // An address starts where its word does, past opening marks, and its host ends the word's label.
            val before = text.substring(0, m.range.first).takeLastWhile(::inHost).let(::trimmed)
            val next = text.getOrNull(m.range.last + 1)
            val whole = m.groupValues[3].isNotEmpty() || next == null || !inHost(next) || next == '.' || m.groupValues[1].isEmpty() && opening(next.code)
            val alone = before.isEmpty() || m.groupValues[1].isNotEmpty() || onTrusted(before + m.groupValues[2])
            val ours = alone && whole && onTrusted(m.groupValues[2])
            if (m.range.first >= at && ours) {
                out.append(text, at, maxOf(at, m.range.first - if (m.groupValues[1].isEmpty()) before.length else 0)).append(if (m.groupValues[3].isEmpty()) "w" else if (next?.isLetterOrDigit() == true) " q" else " ")
                // A bare address ends before another one in its path, for a reader that starts only at a scheme or `www.`.
                val inner = if (m.groupValues[1].isEmpty()) INNER.find(m.groupValues[3])?.range?.first else null
                at = if (inner == null) m.range.last + 1 else m.groups[3]!!.range.first + inner
                search = at
            }
            match = address.find(text, search)
        }
        return out.append(text, at, text.length).toString()
    }

    private fun words(text: String): List<String> = buildList {
        val word = StringBuilder()
        for (c in "$text ") if (inHost(c)) word.append(c) else if (word.isNotEmpty()) { add(word.toString()); word.clear() }
    }

    /** The untrusted hosts [word] could be read as: any label that starts with a top-level domain, after another label. */
    private fun hosts(word: String): List<String> {
        val labels = word.split('.', '\u3002', '\uFF0E', '\uFF61')
        val named = (1..labels.lastIndex).mapNotNull { i ->
            val end = domainEnd(labels[i])
            (labels.take(i) + labels[i].take(end)).joinToString(".").takeIf { end > 0 && labels[i - 1].isNotEmpty() && !onTrusted(trimmed(it)) }
        }
        val numbered = (0..labels.size - IPV4_PARTS).map { labels.subList(it, it + IPV4_PARTS) }.filter { four ->
            four.first().takeLastWhile(::digit).octet() && four[1].octet() && four[2].octet() && four.last().takeWhile(::digit).octet()
        }.map { four -> (listOf(four.first().takeLastWhile(::digit)) + four.subList(1, IPV4_PARTS - 1) + four.last().takeWhile(::digit)).joinToString(".") }.filterNot(::onTrusted)
        // A linkifier reads the longest host it can, so a word whose longest one is trusted holds no other.
        val longest = (labels.lastIndex downTo 1).firstOrNull { domainEnd(labels[it]) > 0 }
        val ours = longest != null && onTrusted(trimmed((labels.take(longest) + labels[longest].take(domainEnd(labels[longest]))).joinToString(".")))
        return (if (ours) emptyList() else named) + numbered
    }

    private fun digit(c: Char) = c in '0'..'9'

    private fun String.octet() = length in 1..3 && all(::digit)

    /** How much of [label], as written or as [IDN] maps it, is a top-level domain; 0 when none. */
    private fun domainEnd(label: String): Int {
        val ends = (2..minOf(label.length, MAX_LABEL)).filter { it == label.length || !Character.isLetter(label[it]) || !Character.isLetter(label[it - 1]) }
        return ends.firstOrNull { end -> label.take(end).lowercase(Locale.ROOT) in DOMAINS } ?: if (mapped(label) in DOMAINS) label.length else 0
    }

    private fun mapped(label: String): String = runCatching { IDN.toASCII(label, IDN.ALLOW_UNASSIGNED).lowercase(Locale.ROOT) }.getOrDefault("")

    private fun trimmed(host: String): String {
        var i = 0
        while (i < host.length && opening(host.codePointAt(i))) i += Character.charCount(host.codePointAt(i))
        return host.substring(i)
    }

    fun onTrusted(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT).trimEnd('.')
        return h in LOOPBACK || h.endsWith(".localhost") || trusted.any { it.substringAfter('.') == h.trimStart('.') && '.' in h.trimStart('.') } || trusted.any { h == it || h.endsWith(".$it") }
    }

    companion object {
        private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")
        private const val HEX = 16
        private const val IPV4_PARTS = 4
        private const val MAX_LABEL = 63
        private val REFERENCE = Regex("&#(?:([0-9]{1,7})|[xX]([0-9A-Fa-f]{1,6}));?")
        /** Two dots or more in a row: no host goes on past an empty label. */
        private val EMPTY_LABEL = Regex("(?<=[.\u3002\uFF0E\uFF61])(?=[.\u3002\uFF0E\uFF61])")
        private val PAST_ASCII = Regex("[^\\x00-\\x7F]+")
        /** Named references that fold to letters, digits or nothing. */
        private val NAMES = mapOf(
            "copf" to "\uD835\uDD54", "oopf" to "\uD835\uDD60", "mopf" to "\uD835\uDD5E", "ordm" to "\u00BA", "ordf" to "\u00AA", "sup1" to "\u00B9",
            "sup2" to "\u00B2", "sup3" to "\u00B3", "shy" to "", "zwnj" to "", "trade" to "\u2122", "period" to ".", "colon" to ":", "sol" to "/",
        )
        private val NAME = Regex("&(?:ord[mf]|sup[123]|shy);?|&[a-z]{2,6};")
        private val INNER = Regex("[A-Za-z][A-Za-z0-9+.-]*+://|://|[Ww]{3}\\.")
        private val ESCAPE = Regex("\\\\(?=[.:/@])")
        private val SCHEME = Regex("[^\\s:]*://|(?<![a-z0-9+.-])(?:https?|intent|javascript|data|file|mailto|sms|tel|ftp|wss?):(?=[!-~])", RegexOption.IGNORE_CASE)

        /** An address on some ASCII host: its scheme, host, and a port and path as the strictest linkifier reads them. */
        private const val HOST = "([A-Za-z0-9][A-Za-z0-9_-]*+(?:\\.[A-Za-z0-9_-]++)++|(?i:localhost)|\\[::1])"
        private const val PATH = "((?::[0-9]{1,5}+(?![0-9]))?(?:(?:/|\\?(?![.,;:!?]))(?:[A-Za-z0-9_~/#@$&*+=]|-(?!--)|%[0-9A-Fa-f]{2}|[.,;:!?](?![.,;:!?]))*+)?+)"
        private val WEB = Regex("([Hh][Tt][Tt][Pp][Ss]?://)$HOST$PATH")
        private val BARE = Regex("()$HOST$PATH")

        /** Every top-level domain on the Public Suffix List, as written and as punycode. */
        val DOMAINS: Set<String> by lazy {
            val lines = checkNotNull(HostFinder::class.java.getResource("/dev/locus/core/agent/public_suffix_list.dat")).readText().lines()
            lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }.map { it.substringBefore(' ').substringAfterLast('.') }.distinct()
                .flatMap { listOf(it, IDN.toASCII(it, IDN.ALLOW_UNASSIGNED)) }.toSet()
        }

        private fun inHost(c: Char) = if (c.code < 0x80) c.isLetterOrDigit() || c in ".-_~" else !Character.isWhitespace(c) && !Character.isSpaceChar(c) && !c.isISOControl()

        /** Marks that open or join a sentence, which no host starts with. */
        private fun opening(c: Int) = c >= 0x80 && Character.getType(c).toByte() in setOf(
            Character.START_PUNCTUATION, Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
            Character.DASH_PUNCTUATION, Character.OTHER_PUNCTUATION,
        )

        fun invisible(c: Int) = Character.getType(c) == Character.FORMAT.toInt() || Character.getType(c) == Character.CONTROL.toInt() && c !in 9..13 ||
            c in 0xFE00..0xFE0F || c in 0xE0000..0xE0FFF || c in 0x180B..0x180F || c in 0x17B4..0x17B5 || c in 0x115F..0x1160 ||
            c in setOf(0x034F, 0x3164, 0xFFA0, 0x2065) || c in 0xFFF0..0xFFF8
    }
}
