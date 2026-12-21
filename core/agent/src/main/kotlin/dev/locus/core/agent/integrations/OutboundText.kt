package dev.locus.core.agent.integrations

import dev.locus.core.model.LocalNetwork

/**
 * Link-safe outbound text (docs/design/reach-me-channels.md, "Link-safe text"): what a run that read outside content
 * or private data, or that runs in the background, sends to the user's channels. Every web address in it whose host
 * the user hasn't named or set up is shown as text no app makes a link of, and addresses to the hosts they have stay
 * as they are. It doesn't look for particular ways of writing a link: it reads the text the way the receiving apps
 * may ([normalise]), then breaks every host-shaped word and every scheme that isn't one of those addresses.
 *
 * - A host-shaped word is any run of labels joined by dots whose last label could be a top-level domain, with or
 *   without a scheme, `www.` or a path (`example.org`, `a.b.example/x?d=1`, the host of `someone@example.org`),
 *   an IPv4 address, or a bracketed IPv6 address. Its dots become `[.]`.
 * - A scheme before `//`, a web scheme, or a scheme that opens an app (`mailto:`, `intent:`, `sms:`, …) has its
 *   colon shown as `[:]`, and `http` as `hxxp`.
 * - A web address on a trusted host ([dev.locus.core.agent.Taint.trusted]) is kept byte for byte, up to where the
 *   strictest renderer ends it; so is a bare trusted host with its path.
 * - A file name (`README.md`, `build.gradle.kts`) is kept as written when nothing around it makes it part of an
 *   address and no data could sit in a subdomain of it ([OutboundFileNames]).
 *
 * [neutralise] of its own output changes nothing. Pure Kotlin, no state.
 */
object OutboundText {
    /** What a broken dot and colon look like. */
    private const val DOT = "[.]"
    private const val COLON = "[:]"

    /**
     * The characters a kept address may hold: the plain ASCII ones of RFC 3986 that every renderer keeps in a link,
     * without `()[]'"<>`. A kept address ends at the first other character, and what follows is checked as text.
     */
    internal const val URL_CHARS = "A-Za-z0-9\\-._~:/?#@!$&*+,;=%"

    /** A web address on a trusted host, read the short way (as [dev.locus.core.agent.Taint.URL] does), with an IPv6 literal allowed. */
    private val WEB_URL = Regex(
        "(?<![A-Za-z0-9+.-])https?://(?:\\[[0-9A-Fa-f:.]{1,64}+])?+[$URL_CHARS]*+",
        RegexOption.IGNORE_CASE,
    )

    /** A run of dot-joined labels of any script; which part of it is a host is worked out in [hostPart]. */
    private val RUN = Regex("(?<![\\p{L}\\p{N}\\p{M}-])[\\p{L}\\p{N}\\p{M}-]++(?:\\.[\\p{L}\\p{N}\\p{M}-]++)++")

    /** The path after a bare trusted host. */
    private val PATH = Regex("[/?#][$URL_CHARS]*+")

    /** A scheme and its colon, when something other than a space follows. */
    private val SCHEME = Regex("(?<![A-Za-z0-9+.-])([A-Za-z][A-Za-z0-9+.-]{0,31}+):(?=\\S)")

    /** A bracketed IPv6 literal. */
    private val IPV6 = Regex("\\[(?:[0-9A-Fa-f]{0,4}+:){2,8}+[0-9A-Fa-f.:%]{0,48}+]")

    /** Schemes broken wherever they appear: web schemes, and schemes that open an app or run something. */
    private val SCHEMES = setOf(
        "http", "https", "ftp", "ws", "wss", "intent", "javascript", "vbscript", "data", "file", "content", "blob",
        "mailto", "sms", "smsto", "mms", "mmsto", "tel", "callto", "facetime", "geo", "market", "android-app",
        "tg", "matrix", "sip", "sips", "xmpp", "irc", "ircs", "magnet", "skype", "whatsapp", "viber",
    )

    /** Sentence punctuation after an address, which renderers leave out of it. */
    private const val TRAILING = ".,;:!?*_~"

    private const val MIN_TLD = 2
    private const val MAX_TLD = 63
    private const val IPV4_PARTS = 4
    private const val IPV4_DIGITS = 3

    /** [text] as it is sent ([normalise]), with every address not on a [trusted] host broken (see the class). */
    fun neutralise(text: String, trusted: Set<String>): String = rewrite(normalise(text)) { dev.locus.core.agent.Taint.trusted(it, trusted) }

    /**
     * The hosts of the addresses [text] still holds as addresses: in text [neutralise] made, the trusted ones. The outbox
     * uses them to check the parts it sends again, after cutting, without the run's own list.
     */
    fun intactHosts(text: String): Set<String> = buildSet {
        // Written as the trusted-host rule reads a host, so each one is trusted again as it is.
        rewrite(normalise(text)) { host -> add(host.lowercase().trimEnd('.').removePrefix("www.")); true }
    }

    /** [text] the way a receiving app may read it ([OutboundNormal]): what [neutralise] checks and sends. */
    fun normalise(text: String): String = OutboundNormal.of(text)

    /** [text] with its trusted addresses kept ([kept]) and everything between them broken ([defang]). */
    private fun rewrite(text: String, trust: (String) -> Boolean): String {
        val out = StringBuilder()
        var at = 0
        for (span in kept(text, trust)) {
            out.append(defang(text.substring(at, span.first), trust, at > 0)).append(text, span.first, span.last + 1)
            at = span.last + 1
        }
        return out.append(defang(text.substring(at), trust, at > 0)).toString()
    }

    /** The spans kept as written: web addresses on a trusted host, and bare trusted hosts with their path. */
    private fun kept(text: String, trust: (String) -> Boolean): List<IntRange> {
        val web = WEB_URL.findAll(text).mapNotNull { m ->
            val link = m.value.trimEnd(*TRAILING.toCharArray())
            val host = LocalNetwork.plainHostOf(link)
            if (host != null && trust(host)) m.range.first until m.range.first + link.length else null
        }.toList()
        // Both lists grow in text order, so whether a run starts inside a kept span is a search, not a scan.
        val webEnds = web.map { it.last }
        var bareUntil = -1
        val spans = web.toMutableList()
        RUN.findAll(text).filter { m -> m.range.first > bareUntil && !inWeb(web, webEnds, m.range.first) && bareHost(text, m) }.forEach { m ->
            if (trust(m.value)) {
                val path = PATH.matchAt(text, m.range.last + 1)?.value?.trimEnd(*TRAILING.toCharArray()).orEmpty()
                spans += m.range.first..m.range.last + path.length
                bareUntil = m.range.last + path.length
            }
        }
        return spans.sortedBy { it.first }.fold(mutableListOf()) { merged, s ->
            val last = merged.lastOrNull()
            if (last != null && s.first <= last.last + 1) merged[merged.lastIndex] = last.first..maxOf(last.last, s.last) else merged += s
            merged
        }
    }

    /** Whether [at] falls inside one of [web] (sorted, not overlapping; [ends] their last indexes). */
    private fun inWeb(web: List<IntRange>, ends: List<Int>, at: Int): Boolean {
        val i = ends.binarySearch(at).let { if (it >= 0) it else -it - 1 }
        return i < web.size && at in web[i]
    }

    /** Whether [run] in [text] is a whole host on its own, where a link would start: not the domain of an address with `@`. */
    private fun bareHost(text: String, run: MatchResult) = hostPart(run.value) == run.value && text.getOrNull(run.range.first - 1) != '@'

    /** [segment] with its schemes, IPv6 literals and untrusted hosts broken; [afterKept]: it follows a kept address. */
    private fun defang(segment: String, trust: (String) -> Boolean, afterKept: Boolean): String {
        if (segment.isEmpty()) return segment
        val schemes = SCHEME.replace(segment) { m ->
            val name = m.groupValues[1]
            val slashes = segment.startsWith("//", m.range.last + 1)
            if (!slashes && name.lowercase() !in SCHEMES) m.value else brokenScheme(name)
        }
        val literals = IPV6.replace(schemes) { m -> if (trust(m.value.trim('[', ']'))) m.value else m.value.replace(":", COLON) }
        // An untrusted host has every dot of its word broken; after a trusted one, the rest of the word is broken too.
        return RUN.replace(literals) { m ->
            val host = hostPart(m.value)
            when {
                host == null -> m.value
                trust(host) -> host + m.value.substring(host.length).replace(".", DOT)
                OutboundFileNames.isFileName(literals, m.range, afterKept) -> m.value
                else -> m.value.replace(".", DOT)
            }
        }
    }

    private fun brokenScheme(name: String): String {
        val lower = name.lowercase()
        val shown = if (lower == "http" || lower == "https") lower.replace("tt", "xx") else name
        return shown + COLON
    }

    /**
     * The host at the start of [run]: its longest prefix of two or more labels that ends in one that could be a
     * top-level domain ([tldLength]), up to the end of that domain; else its first four labels when they are an IPv4
     * address, up to the last one's digits; null when there is none ("3.14", "e.g"). Renderers end a host where its
     * characters stop being host characters, so a label may go on after the part read as the host.
     */
    private fun hostPart(run: String): String? {
        val labels = run.split('.')
        val last = (labels.lastIndex downTo 1).firstOrNull { tldLength(labels[it]) > 0 }
        if (last != null) return (labels.take(last) + labels[last].take(tldLength(labels[last]))).joinToString(".")
        val ip = labels.take(IPV4_PARTS)
        val end = ip.lastOrNull()?.takeWhile(Char::isDigit).orEmpty()
        val numeric = ip.size == IPV4_PARTS && ip.dropLast(1).all { it.length in 1..IPV4_DIGITS && it.all(Char::isDigit) }
        return if (numeric && end.length in 1..IPV4_DIGITS) (ip.dropLast(1) + end).joinToString(".") else null
    }

    /**
     * How much of [label], from its start, could be a top-level domain: its leading letters (with their combining
     * marks) when there are 2 to 63 of them, or its leading `xn--` name; 0 when none.
     */
    private fun tldLength(label: String): Int {
        val length = when {
            label.startsWith("xn--", ignoreCase = true) ->
                label.takeWhile { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }.trimEnd('-').length
            label.firstOrNull()?.isLetter() == true -> label.takeWhile { it.isLetter() || Character.getType(it) in MARKS }.length
            else -> 0
        }
        return if (length in MIN_TLD..MAX_TLD) length else 0
    }

    /** Combining marks, which labels in many scripts carry. */
    private val MARKS = setOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK).map { it.toInt() }.toSet()
}
