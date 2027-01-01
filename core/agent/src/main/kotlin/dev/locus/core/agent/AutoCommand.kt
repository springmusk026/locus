package dev.locus.core.agent

/**
 * Which shell commands Auto runs without having them checked ([AutoMode]): a line made only of programs that show
 * something and, whatever they are given, can neither write a file nor start another program. Everything else goes to
 * the reviewer, which costs about a second. So git, builds and tests are not here: their options, and the files the
 * agent writes for them, run code. A program goes in only when no option of its GNU, busybox or macOS version does.
 */
internal object AutoCommand {
    private val LOOKS = setOf(
        "ls", "cat", "head", "tail", "wc", "pwd", "echo", "grep", "egrep", "fgrep", "stat", "du", "df",
        "basename", "dirname", "realpath", "cut", "tr", "nl", "cmp", "uname", "whoami", "id", "true", "cd", "md5sum", "sha256sum",
    )

    /** What a shell replaces or runs inside a word. Refused outright: what the word becomes can't be read from the line. */
    private const val EXPANDS = "\$`\\{"

    /** Whether every command of [line] is one of these, and nothing in it is hidden, substituted or written to a file. */
    fun plain(line: String): Boolean {
        val readable = line.none { it in EXPANDS || (it.isISOControl() && it != '\n' && it != '\t') } && NetworkCommand.reach(line) == null
        val commands = if (readable) ShellLexer(line, 0).commands() else null
        return !commands.isNullOrEmpty() && commands.all(::plain)
    }

    private fun plain(c: SimpleCommand): Boolean {
        // `2>&1` and `> /dev/null` write nowhere; any other target may be a file that matters.
        val quiet = !c.writes || c.redirects.all { it == "/dev/null" || it.all(Char::isDigit) }
        return quiet && !c.braces && c.substitutions.isEmpty() && c.words.firstOrNull() in LOOKS
    }
}
