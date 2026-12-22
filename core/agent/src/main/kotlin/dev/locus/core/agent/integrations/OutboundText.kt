package dev.locus.core.agent.integrations

/**
 * Link-safe outbound text (docs/design/reach-me-channels.md, "Link-safe text"): what a run that read outside content
 * or private data, or that runs in the background, sends to the user's channels. Every web address in it whose host
 * the user hasn't named or set up is shown as text no app makes a link of, and addresses to the hosts they have stay
 * as they are. It doesn't look for particular ways of writing a link: it reads the text the way the receiving apps
 * may ([normalise]), then folds it the way a normalising reader does ([OutboundView]) and decides what stays: every
 * character is part of a label but spaces, controls, dots and ASCII punctuation other than `-`, `_` and `~`, and every
 * dot that could join a host is broken.
 *
 * - A word with a dot before a label that could be a top-level domain, or with an IPv4 address in it, has its dots
 *   shown as `[.]` (`example.org`, `a.b.example/x?d=1`, the host of `someone@example.org`, `v1.203.0.113.7`); a
 *   look-alike dot gets a space after it instead ([OutboundDots]). A bracketed IPv6 address has its colons broken.
 * - A colon before `//`, and the colon of a web scheme or of one that opens an app (`mailto:`, `intent:`, `sms:`, …),
 *   is shown as `[:]`, and `http` as `hxxp` ([OutboundSchemes]).
 * - A web address on a trusted host ([dev.locus.core.agent.Taint.trusted]) is kept byte for byte, up to where the
 *   strictest renderer ends it; so is a bare trusted host with its path ([OutboundKept]).
 * - A file name (`build.gradle.kts`, `src/Main.kt:42`) is kept as written when no part of it could be read as an
 *   address ([OutboundFileNames]); one whose extension is also a top-level domain is broken (`README[.]md`).
 *
 * [neutralise] of its own output changes nothing. Pure Kotlin, no state.
 */
object OutboundText {
    /**
     * The characters a kept address may hold: the plain ASCII ones of RFC 3986 that every renderer keeps in a link,
     * without `()[]'"<>`. A kept address ends at the first other character, and what follows is checked as text.
     */
    internal const val URL_CHARS = "A-Za-z0-9\\-._~:/?#@!$&*+,;=%"

    /** The characters of [URL_CHARS] an authority may hold: all but `/`, `?` and `#`, which end it. */
    internal const val AUTHORITY_CHARS = "A-Za-z0-9\\-._~:@!$&*+,;=%"

    /** Punctuation that is part of a kept address only when it isn't doubled. */
    private const val PUNCTUATION = "[.,;:!?]"

    /**
     * What a kept address may hold after its host and port: a path or query, starting with `/` or `?`, in the
     * characters of [URL_CHARS], read the way the strictest linkifier reads one. A `%` is only part of it as `%XX`, a
     * punctuation mark only when another doesn't follow it, and a `-` only when two more don't. It ends before the first
     * other character, and what follows is checked as text. Shared by [OutboundKept] and [OutboundGuard]'s tap target.
     */
    internal const val URL_TAIL_START = "(?:/|\\?(?!$PUNCTUATION))"
    internal const val URL_TAIL_CHAR = "(?:[A-Za-z0-9_~/#@$&*+=]|-(?!--)|%[0-9A-Fa-f]{2}|$PUNCTUATION(?!$PUNCTUATION))"
    internal const val URL_TAIL = "$URL_TAIL_START$URL_TAIL_CHAR*+"

    /** [text] as it is sent ([normalise]), with every address not on a [trusted] host broken (see the class). */
    fun neutralise(text: String, trusted: Set<String>): String = rewrite(normalise(text)) { dev.locus.core.agent.Taint.trusted(it, trusted) }

    /**
     * The hosts of the addresses [text] still holds as addresses: in text [neutralise] made, the trusted ones. The outbox
     * uses them to check the parts it sends again, after cutting, without the run's own list.
     */
    fun intactHosts(text: String): Set<String> = buildSet {
        // Written as the trusted-host rule reads a host, so each one is trusted again as it is. Only hosts of kept
        // addresses, not ones in their paths: a cut can leave part of a path on its own.
        val kept = OutboundKept.find(OutboundView.of(normalise(text)), { true }, OutboundEdits())
        for (host in kept.hosts) add(host.lowercase().trimEnd('.').removePrefix("www."))
    }

    /** [text] the way a receiving app may read it ([OutboundNormal]): what [neutralise] checks and sends. */
    fun normalise(text: String): String = OutboundNormal.of(text)

    /** [text] with its trusted addresses kept ([OutboundKept]) and every scheme and dot outside them broken. */
    private fun rewrite(text: String, trust: (String) -> Boolean): String {
        val view = OutboundView.of(text)
        val edits = OutboundEdits()
        val kept = OutboundKept.find(view, trust, edits)
        OutboundSchemes.breakAll(view, kept, trust, edits)
        OutboundDots.breakAll(view, kept, edits)
        return edits.applyTo(text)
    }
}
