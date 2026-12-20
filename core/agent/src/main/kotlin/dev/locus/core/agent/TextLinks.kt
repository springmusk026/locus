package dev.locus.core.agent

/**
 * The addresses in text the user's reach-me channels render (Markdown, and Matrix's HTML made from it), found the
 * way those renderers end a link, for the taint and disclosure rules (docs/design/taint.md, "Notification links").
 * Every Markdown link or image destination (`[text](…)`, `![alt](…)`), link reference definition, `<…>` autolink and
 * `href`/`src` value counts, whatever it holds: a renderer may decode entities and backslash escapes in it, or open
 * a scheme other than the web's, so anything there that isn't a plain web address is "an address it chose". Bare web
 * links end at the same characters as [Taint.hostsIn]'s (space, `<>"'()[]`).
 */
object TextLinks {
    /** What stands where a link was taken out: plain text no channel shows as a link. */
    const val REMOVED = "[link removed]"

    /**
     * One address in a text, as written, and what [replace] puts in place of [range]: the whole construct around it
     * where only that leaves plain text (a Markdown destination, a reference definition, an attribute).
     */
    data class Found(val address: String, val range: IntRange, val replacement: String = REMOVED)

    private val FORMS = Regex(
        listOf(
            // A Markdown link or image destination, in angle brackets or up to a space or `)`, with any title, to its `)`.
            "(?<md>\\]\\((?<mdDest>\\s*(?:<[^<>\\n]*>|[^\\s)]*))[^)\\n]*\\)?)",
            // A link reference definition: `[id]: destination` at the start of a line.
            "(?<ref>^ {0,3}\\[[^\\]\\n]+\\]:[ \\t]*(?<refDest><[^<>\\n]*>|\\S+))",
            // An autolink: `<scheme:…>` or `<someone@host>`.
            "(?<auto><(?:[A-Za-z][A-Za-z0-9+.-]{1,31}:[^<>\\s]*|[^<>\\s@]+@[^<>\\s]+)>)",
            // An HTML attribute that opens or loads an address.
            "(?<attr>\\b(?:href|src)\\s*=\\s*(?:\"(?<q2>[^\"]*)\"|'(?<q1>[^']*)'|(?<q0>[^\\s\"'>]+)))",
            // A bare web link.
            "(?<bare>${Taint.URL.pattern})",
        ).joinToString("|"),
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
    )

    /** Sentence punctuation after a bare link: not part of the address. */
    private const val TRAILING = ".,;:!?"

    /** Every address in [text], in order. Empty destinations (`[x]()`) are left out. */
    fun find(text: String): List<Found> = FORMS.findAll(text).mapNotNull(::found).filter { it.address.isNotEmpty() }.toList()

    private fun found(m: MatchResult): Found? {
        val g = m.groups
        val md = g["md"]
        val bare = g["bare"]
        return when {
            // `[text] [link removed]`: two bracketed words, which no renderer links.
            md != null -> Found(unbracket(g["mdDest"]!!.value.trim()), md.range.first + 1..md.range.last, " $REMOVED")
            g["ref"] != null -> Found(unbracket(g["refDest"]!!.value), g["ref"]!!.range)
            g["auto"] != null -> Found(unbracket(g["auto"]!!.value), g["auto"]!!.range)
            g["attr"] != null -> Found((g["q2"] ?: g["q1"] ?: g["q0"])!!.value, g["attr"]!!.range)
            bare != null -> bare.value.trimEnd(*TRAILING.toCharArray()).let { v -> Found(v, bare.range.first until bare.range.first + v.length) }
            else -> null
        }
    }

    private fun unbracket(v: String) = if (v.startsWith("<") && v.endsWith(">")) v.substring(1, v.length - 1) else v

    /** [text] with each address [held] says so for replaced ([Found.replacement]). */
    fun replace(text: String, held: (String) -> Boolean): String {
        val out = StringBuilder()
        var at = 0
        find(text).filter { held(it.address) }.forEach { f ->
            out.append(text, at, f.range.first).append(f.replacement)
            at = f.range.last + 1
        }
        return out.append(text, at, text.length).toString()
    }
}
