package dev.locus.core.agent.integrations

import dev.locus.core.model.LocalNetwork

/**
 * The parts of a text [OutboundText] keeps as written: web addresses on a trusted host, and bare trusted hosts with
 * their path ([find]). Nothing in them is changed; everything else is checked as text. A host is trusted only when it
 * is both as written and as folded ([OutboundView]), so a look-alike can't make another host read as a trusted one. [hosts] are theirs.
 */
internal class OutboundKept private constructor(private val view: OutboundView, private val spans: List<IntRange>, private val hostEnds: Set<Int>, val hosts: List<String>) {
    private val mask = mask(view, spans)
    private val starts = spans.map { it.first }

    /** Whether view char [i] is in a kept part. */
    fun kept(i: Int): Boolean = mask[i]

    /** Whether a bare trusted host, kept without a path, ends at [at] in the text, so a word may go on after it. */
    fun hostEndsAt(at: Int): Boolean = at in hostEnds

    /** The text around [at] between kept parts, as [from] until [until]. */
    fun between(at: Int): Pair<Int, Int> {
        val i = starts.binarySearch(at).let { if (it >= 0) it else -it - 1 }
        val from = if (i > 0) spans[i - 1].last + 1 else 0
        return from to (spans.getOrNull(i)?.first ?: view.text.length)
    }

    companion object {
        /** Sentence punctuation after an address, which renderers leave out of it. */
        private const val TRAILING = ".,;:!?*_~"

        /** Closing brackets and quotes, which end a host as every linkifier reads it. */
        private const val HOST_STOPS = ")]}>\"'"

        /** What ends an authority as every parser reads it. */
        private const val AUTHORITY_END = "/?#"
        /** A label with no `-` or `_` at either end, or an IPv6 address. */
        private val LABEL = Regex("[^_-]|[^_-][^\\s]*[^_-]")
        private const val JOINING = "_~"
        private const val ASCII_END = 0x80

        /**
         * A web address, read the short way (as [dev.locus.core.agent.Taint.URL] does), with an IPv6 literal allowed:
         * its authority (group 1), up to the first `/`, `?`, `#` or character outside [OutboundText.URL_CHARS], then its
         * path ([OutboundText.URL_TAIL], group 2).
         */
        private val WEB_URL = Regex(
            "(?<![A-Za-z0-9+.-])[Hh][Tt][Tt][Pp][Ss]?://((?:\\[[0-9A-Fa-f:.]{1,64}+])?+[${OutboundText.AUTHORITY_CHARS}]*+)((?:${OutboundText.URL_TAIL})?+)",
        )

        /** The path after a bare trusted host, up to a `://`, a `www.` or a character reference in it. */
        private val PATH = Regex("${OutboundText.URL_TAIL_START}(?:(?!://|[Ww]{3}\\.|&[A-Za-z][A-Za-z0-9]{1,31};)${OutboundText.URL_TAIL_CHAR})*+")
        private const val SCHEME_MARKS = "+.-"

        /**
         * The kept parts of [view]'s text: trusted web addresses first, then bare trusted hosts outside them
         * ([OutboundBareHosts]). Spaces that keep what follows or comes before a kept address out of its host go to [edits].
         */
        fun find(view: OutboundView, trust: (String) -> Boolean, edits: OutboundEdits): OutboundKept {
            val hosts = mutableListOf<String>()
            val web = web(view, trust, edits, hosts)
            val webMask = mask(view, web)
            val hostEnds = mutableSetOf<Int>()
            val bare = OutboundBareHosts.find(view, { webMask[it] }, trust, edits) { host ->
                hosts += view.text.substring(host.first, host.last + 1)
                val path = path(view.text, host)
                if (path == 0) hostEnds += host.last + 1
                host.first..host.last + path
            }
            return OutboundKept(view, merge(web + bare), hostEnds, hosts)
        }

        /**
         * How long the path kept after the bare host at [host] is: none when a linkifier may not know the host's ending
         * ([OutboundHosts.widelyRead]) or it follows an `@`; it stops before a scheme or `www.` in it, where one that reads
         * only those would start an address of its own.
         */
        private fun path(text: String, host: IntRange): Int {
            val hostOnly = text.getOrNull(host.first - 1) == '@' || !OutboundHosts.widelyRead(text.substring(host.first, host.last + 1))
            val whole = if (hostOnly) "" else PATH.matchAt(text, host.last + 1)?.value.orEmpty()
            // The second slash may come after an invisible character, where the path ends.
            val base = whole.removeSuffix(":/")
            val scheme = base != whole || text.startsWith("://", host.last + 1 + whole.length)
            val own = if (scheme) base.trimEnd { it.isLetterOrDigit() || it in SCHEME_MARKS } else whole
            return own.trimEnd(*TRAILING.toCharArray()).length
        }

        /** The trusted web addresses in [view]'s text, each up to where the strictest renderer ends it. */
        private fun web(view: OutboundView, trust: (String) -> Boolean, edits: OutboundEdits, hosts: MutableList<String>): List<IntRange> {
            val text = view.text
            return WEB_URL.findAll(text).mapNotNull { m ->
                val link = m.value.trimEnd(*TRAILING.toCharArray())
                // Few linkifiers read an IPv6 literal, so what follows one is checked as text, its path too.
                val end = if (m.groupValues[1].startsWith("[")) minOf(m.range.first + link.length, m.groups[1]!!.range.last + 1) else m.range.first + link.length
                val next = if (m.groupValues[2].isEmpty() && end < text.length) text.codePointAt(end) else null
                val letter = next?.takeIf { it >= ASCII_END && !Character.isSpaceChar(it) && !Character.isWhitespace(it) }
                val host = LocalNetwork.plainHostOf(link)
                val whole = wholeAuthority(text, m) && fitsBefore(letter)
                if (host == null || !whole || !trustedHost(host, trust)) return@mapNotNull null
                hosts += host
                // A space parts it from characters past plain ASCII, and from a `_` or `~`, that a linkifier would read into it.
                val joins = next != null && text.substring(end, m.range.last + 1).any { it in JOINING }
                if (letter != null || joins) edits.replace(end, end, " ")
                if (joined(text, m.range.first, m.groupValues[2])) edits.replace(m.range.first, m.range.first, " ")
                m.range.first until end
            }.toList()
        }

        /** Whether [host] is trusted as written and as folded, has only labels a linkifier reads whole ([LABEL]) and hides no other host ([OutboundHosts.hidesHost]). */
        private fun trustedHost(host: String, trust: (String) -> Boolean): Boolean {
            if (!host.split('.').all(LABEL::matches)) return false
            return !OutboundHosts.hidesHost(host) && trust(host) && trust(OutboundView.folded(host))
        }

        /**
         * Whether an address at [at] in [text] comes right after a letter or symbol past plain ASCII (`见https://…`), or
         * after a `_` when it has a [path], which a linkifier that doesn't start after a `_` may look for addresses in.
         */
        private fun joined(text: String, at: Int, path: String): Boolean {
            val before = if (at > 0) text.codePointBefore(at) else ' '.code
            return if (before == '_'.code) path.isNotEmpty() else before >= ASCII_END && !OutboundLabels.endsLabel(before)
        }

        /**
         * Whether a web address with no path may be kept before [letter], the code point past plain ASCII (not a space)
         * right after it, if any: one that folds to nothing or to an ASCII character could go on its host as a reader
         * reads it, so it isn't kept.
         */
        private fun fitsBefore(letter: Int?): Boolean {
            val folded = letter?.let { OutboundView.folded(String(Character.toChars(it))) } ?: return true
            return folded.isNotEmpty() && folded[0].code >= ASCII_END
        }

        /**
         * Whether the authority of [web], a [WEB_URL] match in [text], is all of it as any parser reads it: one that
         * ends in punctuation is followed by the end, a space or a plain ASCII mark no host holds (a closing bracket or
         * quote), and no `@` follows it before a path, query, fragment or space, which would make it user info before
         * another host.
         */
        private fun wholeAuthority(text: String, web: MatchResult): Boolean {
            val (authority, tail) = web.destructured
            val end = web.range.last + 1
            val punctuated = authority.lastOrNull()?.let { it in TRAILING } != false
            // A dot before the port ends the host there for some readers.
            val dotted = ".:" in authority
            if (tail.isNotEmpty() || dotted) return !punctuated && !dotted
            var i = end
            while (i < text.length && text[i] !in AUTHORITY_END && !text[i].isWhitespace()) i++
            val next = text.getOrNull(end)
            // Not after a `_`, which a linkifier may read as part of the host.
            val closed = next == null || next.isWhitespace() || next in HOST_STOPS && !authority.endsWith('_')
            return (!punctuated || closed) && '@' !in text.substring(end, i)
        }

        /** [spans] in text order, overlapping ones made one. */
        private fun merge(spans: List<IntRange>): List<IntRange> = spans.sortedBy { it.first }.fold(mutableListOf()) { merged, s ->
            val last = merged.lastOrNull()
            if (last != null && s.first <= last.last + 1) merged[merged.lastIndex] = last.first..maxOf(last.last, s.last) else merged += s
            merged
        }

        /** For each char of [view], whether the text it came from is in one of [spans] (sorted, not overlapping). */
        private fun mask(view: OutboundView, spans: List<IntRange>): BooleanArray {
            val sorted = spans.sortedBy { it.first }
            val out = BooleanArray(view.length)
            var s = 0
            for (i in 0 until view.length) {
                val at = view.start(i)
                while (s < sorted.size && sorted[s].last < at) s++
                out[i] = s < sorted.size && at >= sorted[s].first
            }
            return out
        }
    }
}
