package dev.locus.core.agent.integrations

/**
 * Schemes and IPv6 literals outside kept addresses, read on the view ([OutboundView]) so look-alike colons and
 * letters count, for [OutboundText]:
 * - a colon (whatever code point it is written as) before `//` is shown as `[:]`, whatever comes before it;
 * - so is the colon of a known scheme ([SCHEMES]) that something other than a space follows, unless the colon isn't
 *   an ASCII `:` and what follows isn't ASCII either (`file：报告` is prose);
 *   `http` and `https` count whatever comes right before them, the others at the start of a word, after a dot or
 *   after a character past plain ASCII;
 * - a scheme written `http` or `https` in plain ASCII is shown as `hxxp` or `hxxps`; any other keeps its name;
 * - a bracketed IPv6 literal not on a trusted host has its colons shown as `[:]`.
 */
internal object OutboundSchemes {
    private const val COLON = "[:]"

    private const val MAX_NAME = 32
    private const val BETWEEN = "/\\${OutboundView.OPAQUE}"
    private const val SCHEME_CHARS = "+-"

    /** A bracketed IPv6 literal, in the view (lower-case). */
    private val IPV6 = Regex("\\[(?:[0-9a-f]{0,4}+:){2,8}+[0-9a-f.:%]{0,48}+]")

    /** Schemes broken wherever they appear: web schemes, and schemes that open an app or run something. */
    private val SCHEMES = setOf(
        "http", "https", "ftp", "ws", "wss", "intent", "javascript", "vbscript", "data", "file", "content", "blob",
        "mailto", "sms", "smsto", "mms", "mmsto", "tel", "callto", "facetime", "geo", "market", "android-app",
        "tg", "matrix", "sip", "sips", "xmpp", "irc", "ircs", "magnet", "skype", "whatsapp", "viber",
    )

    private val WEB = setOf("http", "https")
    private val LENGTHS = SCHEMES.maxOf { it.length } downTo SCHEMES.minOf { it.length }

    /** Every scheme and IPv6 literal of [view] outside [kept] broken, as [edits]. */
    fun breakAll(view: OutboundView, kept: OutboundKept, trust: (String) -> Boolean, edits: OutboundEdits) {
        for (i in 0 until view.length) {
            if (view[i] == ':' && !kept.kept(i)) colon(view, i, kept, edits)
        }
        for (m in IPV6.findAll(view.asString())) literal(view, m.range, kept, trust, edits)
    }

    /** The IPv6 literal at [range] of the view has its colons broken, unless it is kept or on a trusted host. */
    private fun literal(view: OutboundView, range: IntRange, kept: OutboundKept, trust: (String) -> Boolean, edits: OutboundEdits) {
        val inner = range.first + 1 until range.last
        if (kept.kept(range.first) || inner.isEmpty()) return
        val written = view.text.substring(view.start(inner.first), view.end(inner.last))
        val trusted = trust(view.substring(inner.first, inner.last + 1)) && trust(written)
        if (!trusted) for (i in inner) if (view[i] == ':' && alone(view, i)) edits.replace(view.start(i), view.end(i), COLON)
    }

    /** The colon at view char [at] broken when a scheme or `//` makes it one (see the object). */
    private fun colon(view: OutboundView, at: Int, kept: OutboundKept, edits: OutboundEdits) {
        val slashes = slashesAfter(view, at)
        val name = nameBefore(view, at)?.takeUnless { kept.kept(it.first) }
        val known = (name != null || unknownName(view, at)) && opens(view, at)
        if (!slashes && !known) return
        // A code point that folds to more than the colon is shown as what it folds to.
        val shown = if (alone(view, at)) COLON else OutboundView.folded(view.text.substring(view.start(at), view.end(at))).replace(":", COLON)
        edits.replace(view.start(at), view.end(at), shown)
        val written = name?.let { view.text.substring(view.start(it.first), view.end(it.last)) }
        val lower = written?.lowercase()
        if (lower == "http" || lower == "https") edits.replace(view.start(name.first), view.end(name.last), lower.replace("tt", "xx"))
    }

    /** Whether what comes right before the colon at [at] holds a character reference left in the text, so it may be any scheme. */
    private fun unknownName(view: OutboundView, at: Int): Boolean {
        val from = (at - 1 downTo maxOf(0, at - MAX_NAME)).takeWhile { view[it] == OutboundView.OPAQUE || schemeChar(view[it]) }
        return from.any { view[it] == OutboundView.OPAQUE }
    }

    /** Whether `//` follows the colon at [at]. A character reference left in the text may decode to nothing, so it doesn't part them. */
    private fun slashesAfter(view: OutboundView, at: Int): Boolean {
        var to = at + 1
        var slashes = 0
        while (to < view.length && slashes < 2 && view[to] in BETWEEN) if (view[to++] == '/') slashes++
        return slashes == 2
    }

    /** Whether something follows the colon at [at] that a scheme may open: not a space, and ASCII unless the colon is. */
    private fun opens(view: OutboundView, at: Int): Boolean {
        val next = if (at + 1 < view.length) view[at + 1] else ' '
        val ascii = view.text[view.start(at)] == ':' || next.code < ASCII_END || next == OutboundView.OPAQUE
        return ascii && !next.isWhitespace() && !Character.isSpaceChar(next)
    }

    /** The view range of the known scheme right before the colon at [at] (see the object), the longest one; null when there is none. */
    private fun nameBefore(view: OutboundView, at: Int): IntRange? {
        val length = LENGTHS.firstOrNull { n ->
            val s = at - n
            val name = if (s >= 0) view.substring(s, at) else ""
            name in SCHEMES && (name in WEB || s == 0 || !schemeChar(view[s - 1]) || view.afterWritten(view.start(s)))
        }
        return length?.let { at - it until at }
    }

    private fun schemeChar(c: Char) = c in 'a'..'z' || c in '0'..'9' || c in SCHEME_CHARS

    /** Whether view char [i] is all its code point folds to, so the code point can be replaced by a broken colon. */
    private fun alone(view: OutboundView, i: Int) =
        (i == 0 || view.start(i - 1) != view.start(i)) && (i + 1 >= view.length || view.start(i + 1) != view.start(i))

    private const val ASCII_END = 0x80
}
