package dev.locus.core.agent.integrations

/**
 * Bare trusted hosts (`docs.example.com/plan`, `me@example.com`) that [OutboundKept] keeps as written. A host is read
 * from a dotted run of the view ([OutboundView]) whose labels hold no soft character, so a quote or dash before or
 * after it doesn't refuse it. It is kept only when:
 * - it is trusted both as written and as folded, and may be trusted at all ([OutboundHosts.hostLength]);
 * - it doesn't go on a label before it ([OutboundLabels.inLabel]: after a `_`, a `~` or a symbol);
 * - its last label doesn't go on as a reader reads it: what follows the host in the view isn't a letter, a digit, a `_` or a code
 *   point read as one ([OutboundLabels.goesOn]), so `trusted.co` before an enclosed `ⓜ` (`trusted.com`) isn't it.
 * When soft characters come right before it, after a label character (`他说“app.example.com`) or at the very start of the
 * text, a space is added before the host, so no linkifier that reads them as label characters makes it part of a longer host.
 */
internal object OutboundBareHosts {
    /**
     * The text ranges of the bare hosts in [view] to keep, each [withPath], outside the chars [web] says are kept already
     * and outside the paths of those before them.
     */
    fun find(view: OutboundView, web: (Int) -> Boolean, trust: (String) -> Boolean, edits: OutboundEdits, withPath: (IntRange) -> IntRange): List<IntRange> {
        val hosts = mutableListOf<IntRange>()
        var i = 0
        while (i < view.length) {
            val start = i
            while (i < view.length && !web(i) && hostChar(view, i)) i++
            if (i == start) {
                i++
                continue
            }
            for (run in runs(labels(view, start, i))) run.takeIf { view.start(it[0].first) > (hosts.lastOrNull()?.last ?: -1) }?.let { host(view, it, trust) }?.let { s ->
                hosts += withPath(view.start(s.first) until view.end(s.last))
                if (afterSoft(view.text, view.start(s.first))) edits.replace(view.start(s.first), view.start(s.first), " ")
            }
        }
        return hosts
    }

    /** The labels of the word from [start] until [end]: what lies between its dots, each as a range of the view (may be empty). */
    private fun labels(view: OutboundView, start: Int, end: Int): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var at = start
        for (i in start until end) {
            if (view[i] == '.') {
                out += at until i
                at = i + 1
            }
        }
        out += at until end
        return out
    }

    /** [labels] cut at their empty ones: the dotted runs a host may be read from, each of two labels or more. */
    private fun runs(labels: List<IntRange>): List<List<IntRange>> {
        val out = mutableListOf<List<IntRange>>()
        var run = mutableListOf<IntRange>()
        for (label in labels + listOf(IntRange.EMPTY)) {
            if (!label.isEmpty()) {
                run += label
                continue
            }
            if (run.size > 1) out += run
            run = mutableListOf()
        }
        return out
    }

    /** The view range of the trusted host at the start of [run], or null (see the object). */
    private fun host(view: OutboundView, run: List<IntRange>, trust: (String) -> Boolean): IntRange? {
        val (length, trustable) = OutboundHosts.hostLength(run.map { view.substring(it.first, it.last + 1) }) ?: return null
        val s = run[0].first
        val e = s + length
        val end = view.end(e - 1)
        val goesOn = e < view.length && OutboundLabels.goesOn(view.codePointAt(e)) || end < view.text.length && OutboundLabels.goesOn(view.text.codePointAt(end))
        val alone = !goesOn && !OutboundLabels.inLabel(view.text, view.start(s))
        // After a `.` its first label may be read as the end of what comes before, unless all of it is.
        val own = s == 0 || view[s - 1] != '.' || OutboundHosts.widelyRead(view.text.substring(view.start(s), end))
        val readings = listOf(view.substring(s, e), view.text.substring(view.start(s), end))
        val trusted = trustable && own && readings.all { trust(it) && !OutboundHosts.hidesHost(it) }
        return if (alone && trusted) s until e else null
    }

    /** Whether soft characters come right before [at] in [text], after a character that may be part of a word or the start. */
    private fun afterSoft(text: String, at: Int): Boolean {
        var i = at
        while (i > 0 && softMark(text.codePointBefore(i))) i -= Character.charCount(text.codePointBefore(i))
        // One that folds to `-` reads as the start of the host's label.
        val dash = i < at && OutboundView.folded(String(Character.toChars(text.codePointBefore(at)))).endsWith('-')
        val opens = i == 0 || dash
        if (i == at || opens) return i < at
        val before = text.codePointBefore(i)
        return if (before < ASCII_END) before.toChar() in WORD_ENDS || OutboundView.labelChar(before.toChar()) else !space(before)
    }

    private fun softMark(cp: Int) = cp >= ASCII_END && OutboundLabels.endsLabel(cp) && !space(cp)

    private fun space(cp: Int) = Character.isWhitespace(cp) || Character.isSpaceChar(cp)

    /** Whether view char [i] may be part of a host read here: a dot, or a label character that isn't soft. */
    private fun hostChar(view: OutboundView, i: Int) = view[i] == '.' || OutboundView.labelChar(view[i]) && !view.soft(i)

    private const val ASCII_END = 0x80

    /** ASCII marks that may end a word before a soft character: a dot, and the end of a character reference. */
    private const val WORD_ENDS = ".;"
}
