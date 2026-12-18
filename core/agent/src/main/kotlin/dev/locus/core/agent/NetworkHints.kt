package dev.locus.core.agent

/**
 * For a command [NetworkCommand] can't read: whether its raw text still shows it reaches the network, so
 * it taints rather than only asking. That is a URL that isn't this phone's loopback, anywhere, or a network
 * client's name in command position: at the start of the line or after `;`, `&&`, `||`, `|`, `&`, `(`, `{`,
 * `$(`, a backtick, a keyword (`then`, `do`, `!`), an assignment, or a wrapper or runner with its options
 * (`watch curl`, `sudo -u x curl`, `timeout 5 curl`, `parallel curl`, `python3 -m curl`). A quoted string is read
 * as a command line when it is the program word, follows `=` (`GIT_SSH_COMMAND='nc h 1'`), or is an argument of
 * a runner (`eval`, `trap`, `watch`, `su`, `tmux`) or an option's value (`sh -c '…'`, `git rebase -x '…'`), but not
 * a message's (`-m`, `--message`, `--title`): `git commit -m 'fix host'` names no client. One pass over the text,
 * strings read at most [MAX_DEPTH] levels deep.
 */
internal object NetworkHints {
    fun of(command: String): NetworkCommand.Reach? =
        Scanner(command, 0).client()?.let { NetworkCommand.Reach(it) } ?: NetworkCommand.URL.takeIf { Loopback.remoteUrl(command) }

    /** Reads one command line for a client's name in command position. */
    private class Scanner(private val text: String, private val depth: Int) {
        private var i = 0
        private val word = StringBuilder()
        private var found: String? = null

        /** The next word is where a command goes. */
        private var position = true

        /** The current simple command's program, once read; a wrapper or runner keeps [position] for what it runs. */
        private var program: String? = null

        /** After a wrapper's option: the next plain word may be its value (`sudo -u x curl`). */
        private var value = false
        private var previous = ""

        fun client(): String? {
            while (found == null && i < text.length) step(text[i])
            if (found == null) endWord()
            return found
        }

        private fun step(c: Char) {
            when {
                c == '\'' || c == '"' -> string(c)
                c == '`' -> nested(text.indexOf('`', i + 1).let { if (it < 0) text.length else it })
                c == '$' && text.getOrNull(i + 1) == '(' -> { endWord(); newCommand(); i += 2 }
                c == '\\' -> { word.append(text.getOrNull(i + 1) ?: ' '); i += 2 }
                c in SEPARATORS -> { endWord(); newCommand(); i++ }
                c.isWhitespace() || c in "<>," -> { endWord(); i++ }
                else -> { word.append(c); i++ }
            }
        }

        private fun newCommand() {
            position = true
            program = null
            value = false
        }

        /** A quoted string: the program word, a command line ([commandString]), or text, which is skipped. */
        private fun string(quote: Char) {
            var close = i + 1
            while (close < text.length && text[close] != quote) close += if (quote == '"' && text[close] == '\\') 2 else 1
            val content = text.substring(i + 1, close.coerceAtMost(text.length))
            val inWord = word.toString()
            when {
                position && program == null && (inWord.isEmpty() || inWord == "$") -> word.append(content)
                commandString(inWord, content) -> {
                    if (depth < MAX_DEPTH) found = Scanner(content, depth + 1).client()
                    position = false
                }
                else -> word.append(' ')
            }
            i = close + 1
        }

        /** A backquoted command, read as a command line. */
        private fun nested(close: Int) {
            endWord()
            if (depth < MAX_DEPTH) found = Scanner(text.substring(i + 1, close), depth + 1).client()
            i = close + 1
        }

        /** A string after `=` or attached to an option, where a command goes, a runner's or an option's (not a message's), or a git alias (`!…`). */
        private fun commandString(inWord: String, content: String): Boolean = when {
            inWord.endsWith("=") || inWord.startsWith("-") || inWord.startsWith("+") -> true
            inWord.isNotEmpty() -> false
            else -> position || program in RUNNERS || content.startsWith("!") || previous.lowercase().endsWith("command") ||
                previous.startsWith("-") && previous !in MESSAGE_OPTIONS
        }

        private fun endWord() {
            if (word.isEmpty()) return
            val w = word.toString().trim().trimStart('!', '$')
            word.clear()
            val name = w.substringAfterLast('/')
            val assignment = ASSIGNMENT.matchEntire(w)
            when {
                assignment != null -> if (assignment.groupValues[2].substringAfterLast('/') in NAMES) found = assignment.groupValues[2].substringAfterLast('/')
                position && name in NAMES -> found = name
                position && w in KEYWORDS -> Unit
                position && program == null -> { program = name; position = name in RUNNERS }
                position -> wrapped(w, name)
                name in RUNS_NEXT || program in PYTHONS && w == "-m" -> position = true
            }
            previous = w
        }

        /** A word after a wrapper or runner: its options and their values, durations, or the program it runs. */
        private fun wrapped(w: String, name: String) {
            when {
                w.startsWith("-") -> value = true
                w.all { it.isDigit() || it in "smhd." } -> Unit
                value -> value = false
                else -> position = name in RUNNERS
            }
        }
    }

    private const val MAX_DEPTH = 4
    private const val SEPARATORS = ";&|(){}\n"
    private val ASSIGNMENT = Regex("([A-Za-z_][A-Za-z0-9_.]*)=(.*)", RegexOption.DOT_MATCHES_ALL)
    private val NAMES = NetworkCommand.CLIENTS + NetworkClients.NAMES
    private val KEYWORDS = setOf("then", "do", "else", "elif", "if", "while", "until", "!", "time")
    private val PYTHONS = setOf("python", "python3", "pypy", "pypy3")
    private val MESSAGE_OPTIONS = setOf("-m", "--message", "-F", "--file", "--title", "--body", "--subject", "--description", "-t")

    /** Words after which the next word is the command they run. */
    private val RUNS_NEXT = setOf("run", "exec", "foreach", "which", "type")

    /** Programs whose arguments are a command, or whose quoted arguments are command lines. */
    private val RUNNERS = Runners.NAMES + setOf(
        "eval", "trap", "coproc", "exec", "alias", "sudo", "doas", "env", "nohup", "nice", "ionice", "timeout", "stdbuf", "setsid", "xargs", "command",
        "builtin", "busybox", "toybox", "proot", "torsocks", "tsocks", "proxychains", "proxychains4", "graftcp", "time", "which",
    )
}
