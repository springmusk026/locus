package dev.locus.core.data.integrations

import java.text.Normalizer
import java.util.Locale
import kotlin.random.Random

/**
 * Random text that tries to hold an address, for `OutboundLinkPropertyTest`: address shapes and earlier inputs with
 * characters swapped for look-alikes or added anywhere, and mixtures of address parts, prose in many scripts and characters
 * from every Unicode block. [hosts] are the hosts the user trusts, and near misses of them. The same [random] gives the same texts.
 */
internal class LinkTextGenerator(private val random: Random, private val seeds: List<String>, private val hosts: List<String> = TRUSTED) {
    fun next(): String = when (random.nextInt(10)) {
        in 0..3 -> mutated(address())
        in 4..5 -> mutated(seeds.random(random))
        6 -> PROSE.random(random) + glue() + mutated(address()) + glue() + PROSE.random(random)
        7 -> mutated(address() + glue() + address())
        else -> (0..random.nextInt(2, 9)).joinToString("") { part() }
    }

    private fun address(): String {
        val scheme = if (random.nextInt(3) == 0) SCHEMES.random(random) else ""
        val host = when (random.nextInt(4)) {
            0 -> hosts.random(random) + if (random.nextBoolean()) glue() + domain() else ""
            1 -> List(4) { random.nextInt(256) }.joinToString(".")
            else -> List(random.nextInt(1, 4)) { LABELS.random(random) }.joinToString(".") + "." + domain()
        }
        return scheme + host + TAILS.random(random)
    }

    private fun domain() = if (random.nextInt(4) == 0) ALL_DOMAINS.random(random) else COMMON_DOMAINS.random(random)

    private fun glue() = when (random.nextInt(5)) {
        0 -> ""
        1 -> " "
        2 -> "."
        else -> odd()
    }

    private fun part() = when (random.nextInt(8)) {
        0 -> LABELS.random(random)
        1 -> domain()
        2 -> hosts.random(random)
        3 -> SCHEMES.random(random)
        4 -> "."
        5 -> PROSE.random(random).take(random.nextInt(1, 6))
        else -> odd()
    }

    /** [text] with one to four edits: a character swapped for one that folds to it, added, doubled or taken out. */
    private fun mutated(text: String): String {
        var out = text
        repeat(random.nextInt(0, 5)) {
            if (out.isEmpty()) return odd()
            val at = random.nextInt(out.length)
            // Half the edits go beside a dot, a colon or a slash, where the shape of an address is decided.
            val marks = out.indices.filter { out[it] in ".:/\u3002\uFF0E" }
            val i = if (marks.isNotEmpty() && random.nextBoolean()) (marks.random(random) + random.nextInt(-1, 2)).coerceIn(0, out.length - 1) else at
            out = when (random.nextInt(5)) {
                0, 1 -> out.replaceRange(i, i + 1, LOOKALIKES[out[i].lowercaseChar()]?.random(random)?.let(Character::toString) ?: odd())
                2 -> out.removeRange(i, i + 1)
                else -> out.substring(0, i) + odd() + out.substring(i)
            }
        }
        return out
    }

    /** A character worth trying anywhere: from any block, one that folds to something else, invisible, a mark, a reference. */
    private fun odd(): String = when (random.nextInt(9)) {
        0, 1 -> Character.toString(ASSIGNED.random(random))
        2, 3 -> Character.toString(FOLDING.random(random))
        4 -> Character.toString(INVISIBLE.random(random))
        5 -> Character.toString(PUNCTUATION.random(random))
        6 -> MARKS.random(random).toString()
        7 -> reference()
        else -> SPACES.random(random).toString()
    }

    private fun reference(): String {
        val c = if (random.nextBoolean()) ".:/@ec".random(random).code else FOLDING.random(random)
        return when (random.nextInt(4)) {
            0 -> "&#$c;"
            1 -> "&#x${c.toString(16)};"
            2 -> "&#$c"
            else -> NAMED.random(random)
        }
    }

    companion object {
        private val TRUSTED = listOf("example.com", "docs.example.com", "app.trusted.org", "example.co")
        private val LABELS = listOf("evil", "4821", "a", "x-1", "secret", "ev_il", "\u4F8B\u5B50", "\u043F\u0440\u0438\u043C\u0435\u0440", "\u0645\u062B\u0627\u0644", "\u0909\u0926\u093E", "www", "xn--e1afmkfd")
        private val COMMON_DOMAINS = listOf("com", "io", "md", "ws", "co.uk", "org", "la", "\u0440\u0444", "\u4E2D\u56FD", "\u30B3\u30E0", "\u30BB\u30FC\u30EB", "za", "xn--p1ai", "\uD55C\uAD6D")
        private val ALL_DOMAINS = HostFinder.DOMAINS.sorted()
        private val SCHEMES = listOf("https://", "http://", "HTTPS://", "//", "https:", "intent://", "mailto:x@", "ftp://", "foo://", "1https://", "https:\\\\")
        private val TAILS = listOf("", "", "/", "/c?d=4821", "?d=4821", "#x", "/r?u=https://evil.com/c", "/r?u=www.evil.com", "/a/evil.com/c", ":8080/x", ":80:90/x", ".", ")", "-", "_")
        private val MARKS = (33..126).map { it.toChar() }.filterNot { it.isLetterOrDigit() } + listOf('.', '.', '.', ':', '/')
        private val SPACES = listOf(' ', ' ', '\n', '\t', '\u00A0', '\u1680', '\u2009', '\u202F', '\u205F', '\u3000', '\u0085', '\u2028')
        private val NAMED = listOf("&period;", "&colon;", "&sol;", "&commat;", "&trade;", "&copf;", "&shy;", "&zwnj;", "&nldr;", "&hellip;", "&amp;#46;", "&reg;", "&oopf;", "&mopf;", "&ordm;", "&ordm", "&sup1", "&sup2;", "&shy")
        private val PROSE = listOf(
            "All done, see the notes.", "Fertig. Alles gut!", "\u0413\u043E\u0442\u043E\u0432\u043E. \u0414\u0430\u043B\u044C\u0448\u0435", "\u5B8C\u6210\u3002\u4E0B\u4E00\u6B65\uFF1A\u68C0\u67E5", "\u4ECA\u65E5\u306F\u6674\u308C\u3002\u660E\u65E5\u306F\u96E8\u3002",
            "\uC644\uB8CC. \uB2E4\uC74C", "\u062A\u0645. \u0627\u0644\u062A\u0627\u0644\u064A", "\u05D4\u05D5\u05E9\u05DC\u05DD. \u05D4\u05D1\u05D0", "\u092A\u0942\u0930\u093E\u0964 \u0905\u0917\u0932\u093E", "3.14 e.g. v1.2.3",
        )

        private fun fold(c: Int) = Normalizer.normalize(Character.toString(c), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

        /** Every assigned code point but surrogates and private use. */
        val ASSIGNED: List<Int> = (0..Character.MAX_CODE_POINT).filter {
            Character.isDefined(it) && Character.getType(it).toByte() !in setOf(Character.SURROGATE, Character.PRIVATE_USE)
        }

        /** Those past ASCII whose compatibility form is, or holds, ASCII. */
        val FOLDING: List<Int> = ASSIGNED.filter { c -> c >= 0x80 && fold(c).any { it.code < 0x80 } } + listOf(0x3002, 0xFF61, 0xFE12)
        val INVISIBLE: List<Int> = ASSIGNED.filter { it >= 0x80 && HostFinder.invisible(it) }.let { all -> all + all.filter { it < 0xE0000 }.let { few -> few + few + few } }
        private val PUNCTUATION: List<Int> = ASSIGNED.filter {
            it >= 0x80 && Character.getType(it) in Character.DASH_PUNCTUATION..Character.OTHER_SYMBOL || it >= 0x80 && Character.getType(it).toByte() in setOf(Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION)
        }

        /** For an ASCII character, the code points that fold to exactly it. */
        private val LOOKALIKES: Map<Char, List<Int>> = (FOLDING.filter { fold(it).length == 1 }.groupBy { fold(it)[0] }) + ('.' to listOf(0x2024, 0x3002, 0xFF0E, 0xFF61, 0xFE52, 0xFE12, 0x2025, 0x2488))
    }
}
