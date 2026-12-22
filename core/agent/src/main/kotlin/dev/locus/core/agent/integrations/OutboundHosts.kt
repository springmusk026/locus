package dev.locus.core.agent.integrations

import dev.locus.core.agent.PublicSuffixes

/** How a dotted word reads as a host, and whether a trusted one may stay as written, for [OutboundKept] and [OutboundBareHosts]. */
internal object OutboundHosts {
    private const val IPV4_PARTS = 4
    private val PLAIN = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

    /**
     * Whether an app may link a part of [host] instead of the whole of it: an IPv4 address among its labels (parts of any length, as a reader may stop inside one), or, when
     * one of its labels isn't plain letters, digits and inner `-` ([PLAIN]) or its last isn't one every
     * linkifier knows ([widelyRead]), a label before the last that a host may end in, since a reader that doesn't take such a label may stop there (`evil.com-.example.com`).
     */
    fun hidesHost(host: String): Boolean {
        val labels = host.split('.')
        return labels.size > IPV4_PARTS && OutboundLabels.ipv4At(labels, OutboundLabels.ANY_DIGITS) >= 0 ||
            (!labels.all(PLAIN::matches) || !widelyRead(host)) && (1 until labels.lastIndex).any { OutboundLabels.mayEndHost(labels[it]) }
    }

    /**
     * How a host reads at the start of [labels] (one dotted run, no empty label): how many chars of the run it takes,
     * and whether it may be trusted; null when there is none ("3.14", "e.g"). It is the run's longest prefix of two or
     * more labels that ends in one that could be a top-level domain ([OutboundLabels.tldLength]), up to the end of that domain; else,
     * when four of its labels hold an IPv4 address ([OutboundLabels.ipv4At]), its labels up to the last one's digits, trustable only
     * when the address is the whole start of the run, since an app links that address and not the word. Renderers end
     * a host where its characters stop being host characters, so a label may go on after the part read as the host.
     */
    fun hostLength(labels: List<String>): Pair<Int, Boolean>? {
        val last = (labels.lastIndex downTo 1).firstOrNull { OutboundLabels.tldLength(labels[it]) > 0 }
        val at = if (last == null) OutboundLabels.ipv4At(labels, OutboundLabels.OCTET) else -1
        val upTo = { n: Int -> labels.take(n).sumOf { it.length } + n }
        return when {
            last != null -> upTo(last) + OutboundLabels.tldLength(labels[last]) to true
            at < 0 -> null
            else -> upTo(at + IPV4_PARTS - 1) + labels[at + IPV4_PARTS - 1].takeWhile(Char::isDigit).length to
                (at == 0 && labels[0].all(Char::isDigit))
        }
    }

    /**
     * Whether every linkifier knows [host]'s ending, however old its list is, so it reads the whole host and the path
     * after a bare one: a country's two letters or one of the oldest domains ([OLDEST]), in lower case, or a number.
     */
    fun widelyRead(host: String): Boolean = host.substringAfterLast('.').let { last ->
        last.all(Char::isDigit) || last in OLDEST || last.length == 2 && last.all { it in 'a'..'z' } && PublicSuffixes.isTopLevelDomain(last)
    }

    private val OLDEST = setOf("com", "net", "org", "edu", "gov", "mil", "int", "info", "biz", "name", "mobi", "pro")
}
