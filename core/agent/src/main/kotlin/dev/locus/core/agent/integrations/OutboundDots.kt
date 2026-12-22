package dev.locus.core.agent.integrations

/**
 * Dots outside kept addresses, for [OutboundText], read on the view ([OutboundView]). A word is a run of label
 * characters and dots; for each dot between two labels:
 * - a `.` written as one is broken (`[.]`) when the label after it could be a top-level domain
 *   ([OutboundLabels.mayBeTld], on the folded label), or when it is part of an IPv4 address. A word with one such dot
 *   holds a host, and every `.` in it between two labels is broken, as is every one after a trusted host kept at its
 *   start; a file name ([OutboundFileNames]) stays. After a character that isn't a letter, digit, mark or `-` (a soft
 *   one, a symbol, `_`, `~`) a label of plain ASCII letters and digits counts only when a host may end in it
 *   ([OutboundLabels.mayEndHost]), so `“.gitignore”` stays;
 * - any other code point that folds to a dot (an ideographic full stop left as prose, `⒈`, `…`) stays, with a space
 *   added after it when something other than a space follows and the label after it may end a host by the Public
 *   Suffix List, folded or up to its first code point that isn't a letter, or the dot is part of an IPv4 address:
 *   "例子。中国" becomes "例子。 中国", while "完成。下一步" and "wait…what" stay.
 */
internal object OutboundDots {
    private const val DOT = "[.]"

    /** Every dot of [view] outside [kept] broken as the object says, as [edits]. */
    fun breakAll(view: OutboundView, kept: OutboundKept, edits: OutboundEdits) {
        var i = 0
        while (i < view.length) {
            val start = i
            while (i < view.length && (view[i] == '.' || view.inWord(i))) i++
            if (i > start) word(Word(view, start, i, kept), kept, edits) else i++
        }
    }

    /** One word's dots broken (see the object). */
    private fun word(w: Word, kept: OutboundKept, edits: OutboundEdits) {
        val view = w.view
        val pieces = w.pieces(kept)
        if (w.dots.isEmpty() || pieces.isEmpty()) return
        // A piece that goes on from a trusted host kept at the start of the word has the rest of the word broken.
        val afterHost = BooleanArray(pieces.size) { p -> pieces[p].first > w.start && kept.hostEndsAt(view.start(pieces[p].first)) }
        val pieceOf = w.pieceOf(pieces)
        val holds = afterHost.copyOf()
        for (k in w.dots.indices) if (pieceOf[k] >= 0 && counts(w, k, edits)) holds[pieceOf[k]] = true
        val broken = BooleanArray(pieces.size) { holds[it] && (afterHost[it] || !fileName(view, pieces[it], kept)) }
        w.dots.forEachIndexed { k, d ->
            val inBroken = pieceOf[k] >= 0 && broken[pieceOf[k]]
            if (inBroken && view.rawDot(d) && w.sits(k)) edits.replace(view.start(d), view.end(d), DOT)
        }
    }

    /**
     * Whether dot [k] of [w] makes the word hold a host: a `.` before a label that could be a top-level domain, or any
     * dot of an IPv4 address. A look-alike dot that counts by the label after it gets a space after its code point.
     */
    private fun counts(w: Word, k: Int, edits: OutboundEdits): Boolean {
        val d = w.dots[k]
        if (!w.view.rawDot(d)) {
            if (lastDotOf(w.view, d, w.end) && (w.ipv4[k] || lookAlikeCounts(w, k))) spaceAfter(w.view, d, edits)
            return w.ipv4[k]
        }
        return w.sits(k) && (w.ipv4[k] || rawCounts(w, k))
    }

    /** A space added after the code point of view char [d], unless a space or the end follows it. */
    private fun spaceAfter(view: OutboundView, d: Int, edits: OutboundEdits) {
        val after = view.end(d)
        val next = if (after < view.text.length) view.text.codePointAt(after) else ' '.code
        if (!Character.isWhitespace(next) && !Character.isSpaceChar(next)) edits.replace(after, after, " ")
    }

    /** Whether the `.` that is dot [k] of [w] counts toward a host by the label after it (see the object). */
    private fun rawCounts(w: Word, k: Int): Boolean {
        val view = w.view
        val label = w.after(k)
        val d = w.dots[k]
        var end = label.first
        while (end <= label.last && !view.soft(end)) end++
        val core = view.substring(label.first, end)
        val asciiWord = core.all { it in 'a'..'z' || it in '0'..'9' }
        return OutboundLabels.mayBeTld(view.substring(label.first, label.last + 1)) && (reached(view, d) || !asciiWord || OutboundEndings.endsHost(view, d, core, label))
    }

    /** Whether a letter, digit, mark or `-` comes right before the `.` at view char [d], with nothing invisible between them. */
    private fun reached(view: OutboundView, d: Int): Boolean {
        val plain = d > 0 && view[d - 1] != '.' && !view.soft(d - 1)
        if (!plain || view.end(d - 1) != view.start(d)) return false
        val c = view[d - 1]
        val before = if (Character.isLowSurrogate(c) && d > 1) view.codePointAt(d - 2) else c.code
        return Character.isLetterOrDigit(before) || before == '-'.code || Character.getType(before) in MARKS
    }

    /**
     * Whether the look-alike dot that is dot [k] of [w] counts toward a host: a label character comes before it (the
     * dots right before it read as one with it), and the label after it may end a host (see the object).
     */
    private fun lookAlikeCounts(w: Word, k: Int): Boolean {
        val view = w.view
        val label = w.after(k)
        // Checked first: a long run of dots is then walked back over only from its end.
        return !label.isEmpty() && partBefore(w, k) && OutboundEndings.lookAlikeEnds(view, w.dots[k], label)
    }

    /** Whether something a label may hold comes before dot [k] of [w] and the dots right before it. */
    private fun partBefore(w: Word, k: Int): Boolean {
        var g = w.dots[k]
        while (g > w.start && w.view[g - 1] == '.') g--
        return g > w.start || w.view.afterWritten(w.view.start(w.dots[k])) || w.view.afterWritten(w.view.start(g))
    }

    /** Whether view char [d] is the last dot its code point folds to. */
    private fun lastDotOf(view: OutboundView, d: Int, end: Int): Boolean {
        var i = d + 1
        while (i < end && view.start(i) == view.start(d)) {
            if (view[i] == '.') return false
            i++
        }
        return true
    }

    /** Whether [piece] of the view is a file name ([OutboundFileNames]), read between the kept parts around it. */
    private fun fileName(view: OutboundView, piece: IntRange, kept: OutboundKept): Boolean {
        var a = piece.first
        var b = piece.last
        while (a < b && view[a] == '.') a++
        while (b > a && view[b] == '.') b--
        val (from, until) = kept.between(view.start(a))
        val run = view.start(a) - from until view.end(b) - from
        return OutboundFileNames.isFileName(TextWindow(view.text, from, until), run, from > 0)
    }

    private val MARKS = setOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK).map { it.toInt() }.toSet()
}

/** A word of the view, [start] until [end], for [OutboundDots]: its dots, its labels between them, and its IPv4 addresses. */
private class Word(val view: OutboundView, val start: Int, val end: Int, private val kept: OutboundKept) {
    /** The view index of each dot. */
    val dots: IntArray = (start until end).filter { view[it] == '.' }.toIntArray()

    /** For each dot, whether it is one of an IPv4 address's ([OutboundLabels.ipv4At], on the folded labels). */
    val ipv4: BooleanArray by lazy {
        val marks = BooleanArray(dots.size)
        if (dots.size >= IPV4_DOTS) {
            val labels = (0..dots.size).map { label(it).let { r -> view.substring(r.first, r.last + 1) } }
            // A digit written as another character may end a number for one reader and go on it for another.
            val digits = if (view.pastAscii(start, end)) OutboundLabels.ANY_DIGITS else OutboundLabels.OCTET
            for (w in 0..labels.size - IPV4_DOTS - 1) {
                if (OutboundLabels.ipv4At(labels.subList(w, w + IPV4_DOTS + 1), digits) == 0) for (k in w until w + IPV4_DOTS) marks[k] = true
            }
        }
        marks
    }

    /** Label [j]: what lies before dot [j] and after the one before it (may be empty). */
    fun label(j: Int): IntRange = (if (j == 0) start else dots[j - 1] + 1) until (if (j == dots.size) end else dots[j])

    /** The label after dot [k] up to a kept address in it, which a space may part from it. */
    fun after(k: Int): IntRange = label(k + 1).let { l -> l.first until ((l.firstOrNull { kept.kept(it) }) ?: (l.last + 1)) }

    /** Whether dot [k] sits between two labels, the one before it read folded or as written (`…`, an invisible character). */
    fun sits(k: Int): Boolean = !label(k + 1).isEmpty() && (!label(k).isEmpty() || view.afterWritten(view.start(dots[k])))

    /** For each dot, the index in [pieces] (sorted) of the one it is in, or -1 when it is in a kept part. */
    fun pieceOf(pieces: List<IntRange>): IntArray {
        val out = IntArray(dots.size) { -1 }
        var p = 0
        dots.forEachIndexed { k, d ->
            while (p < pieces.size && pieces[p].last < d) p++
            if (p < pieces.size && d in pieces[p]) out[k] = p
        }
        return out
    }

    /** The stretches of the word outside [kept] parts. */
    fun pieces(kept: OutboundKept): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var from = -1
        for (i in start..end) {
            val inside = i < end && !kept.kept(i)
            if (inside && from < 0) from = i
            if (!inside && from >= 0) {
                out += from until i
                from = -1
            }
        }
        return out
    }

    private companion object {
        const val IPV4_DOTS = 3
    }
}
