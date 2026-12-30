package dev.locus.core.agent

/**
 * One simple command of a shell line: its words, quotes removed, and the targets of its redirections.
 * [inputs] is how many of its redirections read into it (`<`, `<<`, `<<<`, `<&`); [writes] whether one can write
 * (`>`, `>>`, `2>&1`, `<>`).
 */
internal class SimpleCommand(
    val words: List<String>,
    val redirects: List<String>,
    private val inputs: Int = 0,
    val writes: Boolean = false,
    /** One of the words has braces that the shell turns into more words ([BraceReader]). */
    val braces: Boolean = false,
    /** The innermost `( … )` it is in; null outside one. */
    val group: ShellGroup? = null,
) {
    private val bodies = mutableListOf<String?>()

    /** The `$(…)` and the like in its words and redirections: the group each one's commands are in. */
    var substitutions: List<ShellGroup> = emptyList()
        private set

    fun holding(groups: List<ShellGroup>) = apply { substitutions = groups }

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
internal class CommandBuilder(var group: ShellGroup? = null) {
    val commands = mutableListOf<SimpleCommand>()
    val word = StringBuilder()
    var inWord = false
    var quoted = false
    var redirectNext = false
    var inputs = 0
    var writes = false
    private val braces = BraceReader()

    /** After `<<` or `<<-`: the next word is a here-document's delimiter; true when `<<-` strips leading tabs. */
    var hereTabs: Boolean? = null
    val hereDocs = mutableListOf<HereDoc>()

    /** True while the words being read are a `case` pattern, up to its `)`. */
    var pattern = false
        private set
    private var cases = 0

    private var words = mutableListOf<String>()
    private var redirects = mutableListOf<String>()

    /** The groups of the substitutions read into the current command. */
    val substitutions = mutableListOf<ShellGroup>()

    /** After `<<`: the next word is a here-document's delimiter. */
    fun expectsDelimiter(c: Char): Boolean = hereTabs != null && !inWord && ShellWords.delimiterChar(c)

    fun append(text: CharSequence) {
        word.append(text)
        inWord = true
    }

    /** Adds [c], written with no quotes; [expansion] when it is the `{` of a `${…}`. */
    fun bare(c: Char, expansion: Boolean) {
        if (!expansion) braces.read(c)
        append(c.toString())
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
        braces.endWord()
        inWord = false
    }

    /**
     * `case` starts patterns (the first comes before its `)`), `esac` ends them; only in command position: as
     * a command's first word, with no assignment or redirection before it (bash reads `>f case` as a command).
     * The `do` of `for NAME do …` starts a command of its own.
     */
    private fun keyword(text: String) {
        if (text == "do" && !quoted && loopHeader(words)) finish()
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
        finish()
    }

    /** Keeps the words read so far as a command, and starts the next. */
    private fun finish() {
        redirectNext = false
        hereTabs = null
        if (words.isNotEmpty() || redirects.isNotEmpty() || inputs > 0) commands += SimpleCommand(words, redirects, inputs, writes, braces.expands, group).holding(substitutions.toList())
        substitutions.clear()
        words = mutableListOf()
        redirects = mutableListOf()
        inputs = 0
        writes = false
        braces.expands = false
        leading = true
    }

    private companion object {
        /** Words before `case` that still leave it a command's first word. */
        val LEADING = setOf("!", "{", "then", "else", "elif", "do", "if", "while", "until")

        val LOOPS = setOf("for", "select")

        /** [words] end in `for NAME`, a loop over the script's own arguments when `do` comes next. */
        fun loopHeader(words: List<String>): Boolean =
            words.getOrNull(words.lastIndex - 1) in LOOPS && words.getOrNull(words.lastIndex - 2).let { it == null || it in LEADING }
    }
}

/**
 * Finds the braces in a word that the shell turns into several words: `{a,b}`, also nested, and `{1..5}`. Only
 * characters without quotes are handed to it. `{}`, `{a}` and `stash@{0}` stay as they are.
 */
private class BraceReader {
    /** True once a word of the command has such braces. */
    var expands = false
    private var open = false
    private var comma = false
    private var range = false
    private var last = ' '

    fun endWord() {
        open = false
        comma = false
        range = false
        last = ' '
    }

    fun read(c: Char) {
        when (c) {
            '{' -> { open = true; range = false }
            ',' -> comma = comma || open
            '.' -> range = range || open && last == '.'
            '}' -> { expands = expands || comma || range; range = false }
        }
        last = c
    }
}
