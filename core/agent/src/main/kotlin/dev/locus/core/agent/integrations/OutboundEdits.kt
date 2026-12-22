package dev.locus.core.agent.integrations

/**
 * The changes [OutboundText] makes to a text, collected while it reads the text's view ([OutboundView]) and made in
 * one pass at the end, so finding them never rescans what was already changed: a broken dot or colon, a renamed
 * scheme, or a space added after a code point.
 */
internal class OutboundEdits {
    private data class Edit(val start: Int, val end: Int, val with: String)

    private val edits = mutableSetOf<Edit>()

    /** [start] until [end] of the text replaced [with]; with [start] equal to [end], [with] inserted there. */
    fun replace(start: Int, end: Int, with: String) {
        edits += Edit(start, end, with)
    }

    /** [text] with every change made: one found twice is made once, and an insertion goes before a replacement at its place. */
    fun applyTo(text: String): String {
        if (edits.isEmpty()) return text
        val out = StringBuilder(text.length + edits.size * 2)
        var at = 0
        for (e in edits.sortedWith(compareBy<Edit>({ it.start }, { it.end }))) {
            // Changes never overlap; one that would (inside another) is left out rather than garble the text.
            if (e.start < at) continue
            out.append(text, at, e.start).append(e.with)
            at = e.end
        }
        return out.append(text, at, text.length).toString()
    }
}

/** [text] from [start] to [end] as a sequence of its own, read in place, for checks that look around a word. */
internal class TextWindow(private val text: String, private val start: Int, private val end: Int) : CharSequence {
    override val length: Int get() = end - start

    override fun get(index: Int): Char = text[start + index]

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(start + startIndex, start + endIndex)

    override fun toString(): String = text.substring(start, end)
}
