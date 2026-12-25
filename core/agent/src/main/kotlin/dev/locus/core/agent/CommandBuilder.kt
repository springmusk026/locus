package dev.locus.core.agent

/**
 * One simple command of a shell line: its words, quotes removed, and the targets of its redirections.
 * [inputs] is how many of its redirections read into it (`<`, `<<`, `<<<`, `<&`); [writes] whether one can write
 * (`>`, `>>`, `2>&1`, `<>`).
 */
internal class SimpleCommand(val words: List<String>, val redirects: List<String>, private val inputs: Int = 0, val writes: Boolean = false) {
    private val bodies = mutableListOf<String?>()

    /** Adds the body of one of its here-documents ([HereBody.program]: null when the shell expands it). */
    fun hereDoc(body: String?) {
        bodies += body
    }

    /**
     * The text this command reads as its input when that is one here-document whose text is what the
     * command reads; null when it has none, has more than one input, or the shell expands the body.
     */
    val program: String? get() = bodies.singleOrNull()?.takeIf { inputs == 1 }
}

/**
 * Collects [ShellLexer]'s words into simple commands: the current word, the redirection or here-document
 * delimiter it is, and the patterns of a `case` (`a|b)`, `*)`), which are matched, not run.
 */
internal class CommandBuilder {
    val commands = mutableListOf<SimpleCommand>()
    val word = StringBuilder()
    var inWord = false
    var quoted = false
    var redirectNext = false
    var inputs = 0
    var writes = false

    /** After `<<` or `<<-`: the next word is a here-document's delimiter; true when `<<-` strips leading tabs. */
    var hereTabs: Boolean? = null
    val hereDocs = mutableListOf<HereDoc>()

    /** True while the words being read are a `case` pattern, up to its `)`. */
    var pattern = false
        private set
    private var cases = 0

    private var words = mutableListOf<String>()
    private var redirects = mutableListOf<String>()

    /** After `<<`: the next word is a here-document's delimiter. */
    fun expectsDelimiter(c: Char): Boolean = hereTabs != null && !inWord && ShellWords.delimiterChar(c)

    fun append(text: CharSequence) {
        word.append(text)
        inWord = true
    }

    fun endWord() {
        if (!inWord) return
        val tabs = hereTabs
        val text = word.toString()
        when {
            tabs != null -> hereDocs += HereDoc(text, quoted, tabs, commands.size).also { leading = false }
            redirectNext -> redirects += text
            else -> keyword(text).also { words += text; if (text !in LEADING) leading = false }
        }
        hereTabs = null
        redirectNext = false
        quoted = false
        word.clear()
        inWord = false
    }

    /**
     * `case` starts patterns (the first comes before its `)`), `esac` ends them; only in command position: as
     * a command's first word, with no assignment or redirection before it (bash reads `>f case` as a command).
     */
    private fun keyword(text: String) {
        if (quoted || !commandPosition()) return
        if (text == "case") {
            cases++
            pattern = true
        } else if (text == "esac" && cases > 0) {
            cases--
            pattern = false
        }
    }

    /** Nothing but keywords before the current word: no other word, assignment or redirection. */
    private fun commandPosition(): Boolean = leading && redirects.isEmpty() && inputs == 0

    /** Only [LEADING] keywords so far in this command: no other word and no here-document. Kept as words come, so checking is constant time. */
    private var leading = true

    /** `;;` (or `;&`) inside a `case`: a pattern comes next. */
    fun patternNext() {
        if (cases > 0) pattern = true
    }

    /** Inside a `case` pattern: `|` and an opening `(` only separate words, and `)` ends the pattern. */
    fun patternSeparator(c: Char) {
        if (c == ')') endPattern() else endWord()
    }

    /** The `)` after a `case` pattern: the pattern's words are dropped, and `case WORD` kept when it was on the same line. */
    fun endPattern() {
        endWord()
        val at = words.indexOf("case")
        words = if (at >= 0) words.take(at + 2).toMutableList() else mutableListOf()
        pattern = false
        endCommand()
    }

    fun endCommand() {
        endWord()
        redirectNext = false
        hereTabs = null
        if (words.isNotEmpty() || redirects.isNotEmpty() || inputs > 0) commands += SimpleCommand(words, redirects, inputs, writes)
        words = mutableListOf()
        redirects = mutableListOf()
        inputs = 0
        writes = false
        leading = true
    }

    private companion object {
        /** Words before `case` that still leave it a command's first word. */
        val LEADING = setOf("!", "{", "then", "else", "elif", "do", "if", "while", "until")
    }
}
