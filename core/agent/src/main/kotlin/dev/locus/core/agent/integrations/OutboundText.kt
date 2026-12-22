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
 *   a word with an IPv4 address in it (`203.0.113.7`, `v1.203.0.113.7`), or a bracketed IPv6 address. Its dots
 *   become `[.]`.
 * - A scheme before `//`, a web scheme, or a scheme that opens an app (`mailto:`, `intent:`, `sms:`, …) has its
 *   colon shown as `[:]`, and `http` as `hxxp`.
 * - A web address on a trusted host ([dev.locus.core.agent.Taint.trusted]) is kept byte for byte, up to where the
 *   strictest renderer ends it; so is a bare trusted host with its path.
 * - A file name (`build.gradle.kts`, `src/Main.kt:42`) is kept as written when no part of it could be read as an
 *   address ([OutboundFileNames]); one whose extension is also a top-level domain is broken (`README[.]md`).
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

    /** The characters of [URL_CHARS] an authority may hold: all but `/`, `?` and `#`, which end it. */
    private const val AUTHORITY_CHARS = "A-Za-z0-9\\-._~:@!$&*+,;=%"

    /** Punctuation that is part of a kept address only when it isn't doubled. */
    private const val PUNCTUATION = "[.,;:!?]"

    /**
     * What a kept address may hold after its host and port: a path or query, starting with `/` or `?`, in the
     * characters of [URL_CHARS], read the way the strictest linkifier reads one. A `%` is only part of it as `%XX`, a
     * punctuation mark only when another doesn't follow it, and a `-` only when two more don't. It ends before the first
     * other character, and what follows is checked as text. Shared by [WEB_URL], [PATH] and [OutboundGuard]'s tap target.
     */
    internal const val URL_TAIL = "(?:/|\\?(?!$PUNCTUATION))" +
        "(?:[A-Za-z0-9_~/#@$&*+=]|-(?!--)|%[0-9A-Fa-f]{2}|$PUNCTUATION(?!$PUNCTUATION))*+"

    /**
     * A web address, read the short way (as [dev.locus.core.agent.Taint.URL] does), with an IPv6 literal allowed: its
     * authority (group 1), up to the first `/`, `?`, `#` or character outside [URL_CHARS], then its path ([URL_TAIL],
     * group 2).
     */
    private val WEB_URL = Regex(
        "(?<![A-Za-z0-9+.-])https?://((?:\\[[0-9A-Fa-f:.]{1,64}+])?+[$AUTHORITY_CHARS]*+)((?:$URL_TAIL)?+)",
        RegexOption.IGNORE_CASE,
    )

    /** A run of dot-joined labels of any script; which part of it is a host is worked out in [hostPart]. */
    private val RUN = Regex("(?<![\\p{L}\\p{N}\\p{M}-])[\\p{L}\\p{N}\\p{M}-]++(?:\\.[\\p{L}\\p{N}\\p{M}-]++)++")

    /** The path after a bare trusted host. */
    private val PATH = Regex(URL_TAIL)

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

    /** Closing brackets and quotes, which end a host as every linkifier reads it. */
    private const val HOST_STOPS = ")]}>\"'"

    /** What ends an authority as every parser reads it. */
    private const val AUTHORITY_END = "/?#"

    /** Sentence punctuation after an address, which renderers leave out of it. */
    private const val TRAILING = ".,;:!?*_~"

    private const val IPV4_PARTS = 4

    /** How many digits each part of an IPv4 address in a word may have. */
    private val OCTET = 1..3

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
            if (host != null && wholeAuthority(text, m) && trust(host)) m.range.first until m.range.first + link.length else null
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

    /**
     * Whether the authority of [web], a [WEB_URL] match in [text], is all of it as any parser reads it: one that ends in
     * punctuation is followed by the end, a space or a plain ASCII mark no host holds (a closing bracket or quote), and
     * no `@` follows it before a path, query, fragment or space, which would make it user info before another host.
     */
    private fun wholeAuthority(text: String, web: MatchResult): Boolean {
        val (authority, tail) = web.destructured
        val end = web.range.last + 1
        val punctuated = authority.lastOrNull()?.let { it in TRAILING } != false
        if (tail.isNotEmpty()) return !punctuated
        var i = end
        while (i < text.length && text[i] !in AUTHORITY_END && !text[i].isWhitespace()) i++
        val next = text.getOrNull(end)
        // Not after a `_`, which a linkifier may read as part of the host.
        val closed = next == null || next.isWhitespace() || next in HOST_STOPS && !authority.endsWith('_')
        return (!punctuated || closed) && '@' !in text.substring(end, i)
    }

    /** Whether [at] falls inside one of [web] (sorted, not overlapping; [ends] their last indexes). */
    private fun inWeb(web: List<IntRange>, ends: List<Int>, at: Int): Boolean {
        val i = ends.binarySearch(at).let { if (it >= 0) it else -it - 1 }
        return i < web.size && at in web[i]
    }

    /**
     * Whether [run] in [text] is a whole host on its own, where a link would start: not the domain of an address with
     * `@`, and not the end of a longer label ([OutboundLabels.inLabel]).
     */
    private fun bareHost(text: String, run: MatchResult) = hostPart(run.value)?.let { it.trustable && it.text == run.value } == true &&
        text.getOrNull(run.range.first - 1) != '@' && !OutboundLabels.inLabel(text, run.range.first)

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
                host.trustable && !OutboundLabels.inLabel(literals, m.range.first) && trust(host.text) -> host.text + m.value.substring(host.text.length).replace(".", DOT)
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
     * A host read at the start of a word ([hostPart]): [text], and whether it may be trusted. It may not when it is an
     * IPv4 address that begins inside the word, since an app links that address and not the word.
     */
    private class Host(val text: String, val trustable: Boolean)

    /**
     * The host at the start of [run]: its longest prefix of two or more labels that ends in one that could be a
     * top-level domain ([OutboundLabels.tldLength]), up to the end of that domain; else, when four of its labels hold
     * an IPv4 address ([OutboundLabels.ipv4At]), its labels up to the last one's digits, trustable only when the
     * address is the whole start of the word; null when there is none ("3.14", "e.g"). Renderers end a host where its
     * characters stop being host characters, so a label may go on after the part read as the host.
     */
    private fun hostPart(run: String): Host? {
        val labels = run.split('.')
        val last = (labels.lastIndex downTo 1).firstOrNull { OutboundLabels.tldLength(labels[it]) > 0 }
        val at = if (last == null) OutboundLabels.ipv4At(labels, OCTET) else -1
        return when {
            last != null -> Host((labels.take(last) + labels[last].take(OutboundLabels.tldLength(labels[last]))).joinToString("."), true)
            at < 0 -> null
            else -> {
                val end = labels[at + IPV4_PARTS - 1].takeWhile(Char::isDigit)
                Host((labels.take(at + IPV4_PARTS - 1) + end).joinToString("."), at == 0 && labels[0].all(Char::isDigit))
            }
        }
    }
}
