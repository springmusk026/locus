package dev.locus.core.agent

/** What must follow an [Anchor] for it to count: a cheap check on the characters right after it (and before, for [Alone]). */
internal enum class Then {
    Anything,

    /** No ASCII letter, digit or `_` on either side. */
    Alone,

    /** A quote at most, up to eight spaces, then `:` or `=`, as in [SecretScrubber]'s assignments. */
    Assigned,

    /** Whitespace. */
    Space,
}

/** A word to look for, whatever the case of its ASCII letters; finding it sets [bits] in the answer. */
internal class Anchor(text: String, val then: Then = Then.Anything, val bits: Int = 1) {
    val text: String = text.lowercase()
}

/**
 * Looks for many words in one pass over a text (an Aho-Corasick automaton over ASCII, a state per prefix with its next
 * state for every character). It errs one way only: it may say a word is there when what follows it only might fit
 * (any character outside ASCII counts as a space and as a quote), never that it isn't. Text with a letter a
 * case-insensitive pattern folds into ASCII ([FOLDED]) sets every bit.
 */
internal class AnchorMachine(
    anchors: List<Anchor>,
    /** Set by a run of eight or more digits before `:` (a Telegram bot token). */
    private val digitBits: Int,
    /** Whether a `\u` or `\/` escape sets every bit: for text that is JSON and is read once decoded. */
    private val escapes: Boolean,
) {
    private val all = anchors.fold(digitBits) { bits, a -> bits or a.bits }

    /** The next state: [ASCII] entries for each state. */
    private val next: IntArray

    /** By state: the bits set there whatever follows, and the anchors that need a look at what does. */
    private val sure: IntArray
    private val unsure: Array<Array<Anchor>?>

    init {
        val moves = mutableListOf(IntArray(ASCII))
        val ends = mutableListOf<List<Anchor>>(emptyList())
        anchors.forEach { add(it, moves, ends) }
        link(moves, ends)
        next = IntArray(moves.size * ASCII) { moves[it / ASCII][it % ASCII].let { to -> to * ASCII } }
        // A capital goes where its small letter does.
        for (state in moves.indices) for (c in 'A'..'Z') next[state * ASCII + c.code] = next[state * ASCII + c.code + CASE]
        sure = IntArray(ends.size) { s -> ends[s].filter { it.then == Then.Anything }.fold(0) { bits, a -> bits or a.bits } }
        unsure = Array(ends.size) { s -> ends[s].filter { it.then != Then.Anything }.takeIf { it.isNotEmpty() }?.toTypedArray() }
    }

    private fun add(anchor: Anchor, moves: MutableList<IntArray>, ends: MutableList<List<Anchor>>) {
        var state = 0
        for (c in anchor.text) {
            require(c.code < ASCII) { "An anchor is ASCII" }
            if (moves[state][c.code] == 0) {
                moves += IntArray(ASCII)
                ends += emptyList<Anchor>()
                moves[state][c.code] = moves.size - 1
            }
            state = moves[state][c.code]
        }
        ends[state] = ends[state] + anchor
    }

    /** Breadth first, each state's missing moves become its longest proper suffix's, and it ends what that one ends. */
    private fun link(moves: List<IntArray>, ends: MutableList<List<Anchor>>) {
        val fail = IntArray(moves.size)
        val queue = ArrayDeque<Int>()
        for (code in 0 until ASCII) moves[0][code].takeIf { it != 0 }?.let(queue::addLast)
        while (queue.isNotEmpty()) {
            val state = queue.removeFirst()
            ends[state] = ends[state] + ends[fail[state]]
            for (code in 0 until ASCII) {
                val to = moves[state][code]
                if (to == 0) {
                    moves[state][code] = moves[fail[state]][code]
                } else {
                    fail[to] = moves[fail[state]][code]
                    queue.addLast(to)
                }
            }
        }
    }

    /** The bits of every anchor found in [text]; it stops reading once all are set. */
    fun scan(text: String): Int {
        var found = 0
        var state = 0
        var digits = 0
        var i = 0
        while (i < text.length && found != all) {
            val c = text[i]
            if (c.code < ASCII) {
                state = next[state + c.code]
                found = found or ends(text, i, state / ASCII)
                if (c in '0'..'9') {
                    digits++
                } else {
                    if (digits >= TELEGRAM_DIGITS && c == ':') found = found or digitBits
                    digits = 0
                }
            } else {
                state = 0
                digits = 0
            }
            if (everything(text, i, c)) found = all
            i++
        }
        return found
    }

    private fun ends(text: String, i: Int, state: Int): Int {
        var bits = sure[state]
        unsure[state]?.forEach { if (follows(it, text, i)) bits = bits or it.bits }
        return bits
    }

    /** A letter a pattern folds, or an escape that may hide one: nothing can be ruled out. */
    private fun everything(text: String, i: Int, c: Char): Boolean =
        if (c == '\\') escapes && text.getOrNull(i + 1).let { it == 'u' || it == 'U' || it == '/' } else c.code >= ASCII && c in FOLDED

    private fun follows(anchor: Anchor, text: String, end: Int): Boolean = when (anchor.then) {
        Then.Anything -> true
        Then.Alone -> !word(text.getOrNull(end - anchor.text.length)) && !word(text.getOrNull(end + 1))
        Then.Space -> text.getOrNull(end + 1)?.let(::space) == true
        Then.Assigned -> assigned(text, end + 1)
    }

    private fun assigned(text: String, from: Int): Boolean {
        var i = from
        if (i < text.length && text[i] in QUOTES) i++
        val spaces = minOf(text.length, i + MAX_SPACES)
        while (i < spaces && text[i] <= ' ') i++
        return i < text.length && (text[i] == ':' || text[i] == '=' || text[i].code >= ASCII)
    }

    /** Whitespace to any regex engine: Android's `\s` also takes some outside ASCII, so all of that counts. */
    private fun space(c: Char) = c <= ' ' || c.code >= ASCII

    /** ASCII only: a pattern's `\b` sees at least these boundaries, so an anchor [Then.Alone] is never missed. */
    private fun word(c: Char?) = c != null && (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_')

    companion object {
        private const val ASCII = 128
        private const val CASE = 'a' - 'A'
        private const val TELEGRAM_DIGITS = 8
        private const val MAX_SPACES = 8
        private const val QUOTES = "\"'`"

        /**
         * The letters outside ASCII that a case-insensitive pattern matches with ASCII ones on Android, whose regex (ICU)
         * folds case across Unicode, one to several letters too: the sharp s, small and capital (`ss`), the long s (`s`)
         * and the Kelvin sign (`k`). The JVM's folds ASCII only.
         */
        const val FOLDED = "\u00DF\u1E9E\u017F\u212A"
    }
}
