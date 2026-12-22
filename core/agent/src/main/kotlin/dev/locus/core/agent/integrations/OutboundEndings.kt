package dev.locus.core.agent.integrations

/** Whether the label after a dot may end a host by the Public Suffix List, read folded and as written, for [OutboundDots]. */
internal object OutboundEndings {
    /** How many code points after a look-alike dot are read as the label's leading letters. */
    private const val LEADING = 64

    /** Whether [label], after the look-alike dot at view char [d], may end a host. */
    fun lookAlikeEnds(view: OutboundView, d: Int, label: IntRange): Boolean {
        val folded = view.substring(label.first, label.last + 1)
        // After one dot (`⒈`) any word in ASCII letters counts: some apps know domains the list doesn't.
        val one = OutboundView.folded(view.text.substring(view.start(d), view.end(d))).count { it == '.' } == 1
        val ascii = one && folded[0] in 'a'..'z' && OutboundLabels.tldLength(folded) > 0
        return ascii || endsHost(view, d, folded, label) ||
            OutboundLabels.mayBeTld(folded) && OutboundLabels.tldLength(folded) == 0
    }

    /**
     * Whether [label], read from [range] of the view after the dot at view char [d], may end a host: folded, or at a letter
     * as the text writes it, before folding joins more to it.
     */
    fun endsHost(view: OutboundView, d: Int, label: String, range: IntRange): Boolean {
        val written = if (range.isEmpty()) "" else leadingLetters(view, d, view.end(range.last))
        return listOf(label, written, OutboundView.folded(written)).any(OutboundLabels::mayEndHost)
    }

    /** The text after the code point of view char [d], up to the first code point that doesn't fold to letters, or [until]. */
    private fun leadingLetters(view: OutboundView, d: Int, until: Int): String {
        val text = view.text
        var i = view.end(d)
        var n = 0
        while (i < until && n < LEADING) {
            val cp = text.codePointAt(i)
            if (!OutboundLabels.letters(OutboundView.folded(Character.toString(cp)))) break
            i += Character.charCount(cp)
            n++
        }
        return text.substring(view.end(d), i)
    }
}
