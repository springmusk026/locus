package dev.locus.core.markdown.code

/**
 * Finds the coloured pieces of [code] in one pass from left to right. Every character is looked at a bounded number of
 * times: a search ahead either moves the scanner past what it saw, or stays within the line and isn't repeated.
 *
 * What the scanner is inside of (code, a string, a tag, the text between tags) is a stack of [Frame]s, so a template
 * literal can hold code that holds JSX that holds a string. A string that can't span lines sets [limit] to its line's
 * end; there, it and all within it end ([endLine]). That is what keeps a mistake in one line.
 */
internal class CodeScanner(val code: CharSequence, var at: Int, val end: Int, private val out: CodeSpans.Builder) {
    /** No frame reads past this: the end, or the end of the line inside a string that can't span lines. */
    var limit: Int = end
        private set

    /** A search for a regex literal's end found none before here. */
    var noRegexBefore = 0

    private val frames = ArrayList<Frame>()

    /** How many frames were open before the outermost string that ends with its line, or -1. */
    private var lineFloor = -1

    /** A cached line end, right for every offset from the one it was looked up at. */
    private var knownFrom = 0
    private var knownLineEnd = -1

    /** Inside a string that ends with its line, or code in it. */
    val inLine: Boolean get() = lineFloor >= 0

    fun run(root: Frame) {
        frames += root
        while (at < end) {
            if (at >= limit) {
                endLine()
            } else {
                val before = at
                val top = frames.last()
                top.step(this)
                // Every step moves on or opens or closes a frame; this only guards the loop against a rule that doesn't.
                if (at == before && frames.last() === top) at++
            }
        }
    }

    fun open(frame: Frame) {
        frames += frame
    }

    /** Opens [frame], which ends with its line. */
    fun openInLine(frame: Frame) {
        if (lineFloor < 0) {
            lineFloor = frames.size
            limit = lineEnd()
        }
        frames += frame
    }

    fun close() {
        frames.removeAt(frames.lastIndex)
        if (frames.size == lineFloor) release()
    }

    /** A backslash before the line break carries a string on to the next line, as in C and JavaScript. */
    fun continueLine() {
        at = limit + 1
        limit = lineEnd()
    }

    private fun endLine() {
        while (frames.size > lineFloor) frames.removeAt(frames.lastIndex)
        release()
    }

    private fun release() {
        lineFloor = -1
        limit = end
    }

    /** Colours from the scanner's position until [to] and moves there. */
    fun take(to: Int, role: CodeRole?) {
        val stop = minOf(to, limit)
        if (role != null) out.add(at, stop, role)
        at = stop
    }

    /** Scans [at] until [to] in another language, for a script in a page. */
    fun embed(to: Int, grammar: Grammar) {
        CodeScanner(code, at, to, out).run(CodeFrame(grammar))
        at = to
    }

    /** The end of the line [at] is in (its line break, or the end of the text). */
    fun lineEnd(): Int {
        if (at < knownFrom || at > knownLineEnd) {
            knownFrom = at
            var i = at
            while (i < end && code[i] != '\n') i++
            knownLineEnd = i
        }
        return knownLineEnd
    }
}

/** Something the scanner is inside of. [step] reads some of it from the scanner's position. */
internal sealed class Frame {
    abstract fun step(scanner: CodeScanner)
}

/** Whether [text] starts at [offset], within the scanner's reach. */
internal fun CodeScanner.sees(text: String, offset: Int = at, ignoreCase: Boolean = false): Boolean =
    offset + text.length <= limit && code.startsWith(text, offset, ignoreCase)

/** The character at [offset], or a line break outside the scanner's reach. */
internal fun CodeScanner.charAt(offset: Int): Char = if (offset in 0 until limit) code[offset] else '\n'

/** Where [text] next starts from [from] on, or [CodeScanner.limit]. */
internal fun CodeScanner.find(text: String, from: Int, until: Int = limit): Int {
    var i = from
    while (i < until) {
        if (code[i] == text[0] && sees(text, i)) return i
        i++
    }
    return until
}

/** The last character before [offset] that isn't a space, on the same line; a line break if there's none. */
internal fun CodeScanner.before(offset: Int): Char {
    var i = offset - 1
    while (i >= 0 && (code[i] == ' ' || code[i] == '\t')) i--
    return if (i < 0) '\n' else code[i]
}

/** The coloured pieces of [code], read as [language]. */
fun scanCode(code: String, language: CodeLanguage): CodeSpans = scan(code, language)

/** [scanCode] for any text, so that a test can count how often each character is read. */
internal fun scan(code: CharSequence, language: CodeLanguage): CodeSpans {
    val out = CodeSpans.Builder()
    if (language == CodeLanguage.DIFF) scanDiff(code, out) else CodeScanner(code, 0, code.length, out).run(Grammars.root(language, code))
    return out.build()
}

/** A unified diff: whole lines, by their first characters. */
private fun scanDiff(code: CharSequence, out: CodeSpans.Builder) {
    var start = 0
    while (start < code.length) {
        val end = code.indexOf('\n', start).let { if (it < 0) code.length else it }
        val role = when {
            DIFF_HEADERS.any { code.startsWith(it, start) } -> CodeRole.Comment
            code.startsWith("@@", start) -> CodeRole.Mark
            code.startsWith("+", start) -> CodeRole.Text
            code.startsWith("-", start) -> CodeRole.Punctuation
            else -> null
        }
        if (role != null) out.add(start, end, role)
        start = end + 1
    }
}

private val DIFF_HEADERS = listOf("+++ ", "--- ", "diff ", "index ", "\\ ")
