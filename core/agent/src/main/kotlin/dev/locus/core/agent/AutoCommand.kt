package dev.locus.core.agent

/**
 * Which shell commands Auto runs without having them checked ([AutoMode]): a line made only of programs that look at
 * things, or that build and test the work, writing nowhere but where they always do. Everything else goes to the
 * reviewer, which costs about a second: this list only has to hold what a coding task runs all the time, so a command
 * that isn't plainly harmless is left out of it.
 */
internal object AutoCommand {
    /** Programs that only show something, whatever they are given. */
    private val LOOKS = setOf(
        "ls", "cat", "head", "tail", "wc", "pwd", "echo", "printf", "grep", "egrep", "fgrep", "rg", "tree", "which", "type", "stat", "du", "df", "file",
        "basename", "dirname", "realpath", "cut", "tr", "uniq", "nl", "diff", "cmp", "jq", "date", "uname", "whoami", "id", "true", "test", "[", "cd", "md5sum", "sha256sum",
    )

    /** Programs that are harmless with one of these as their first word. */
    private val FIRST_WORDS = mapOf(
        "git" to setOf("status", "log", "show", "diff", "blame", "rev-parse", "ls-files", "shortlog", "describe", "add", "commit"),
        "npm" to setOf("test", "ls", "-v", "--version"),
        "node" to setOf("-v", "--version", "--check"),
        "python3" to setOf("-V", "--version"),
        "cargo" to setOf("check", "test", "build", "clippy", "fmt", "--version"),
        "go" to setOf("test", "vet", "build", "version"),
    )

    /** Whether every command of [line] is one of these, and nothing in it is hidden, substituted or written to a file. */
    fun plain(line: String): Boolean {
        if (NetworkCommand.reach(line) != null) return false
        val commands = ShellLexer(line, 0).commands() ?: return false
        return commands.isNotEmpty() && commands.all(::plain)
    }

    private fun plain(c: SimpleCommand): Boolean {
        val name = c.words.firstOrNull() ?: return false
        // `2>&1` and `> /dev/null` write nowhere; any other target may be a file that matters.
        val quiet = !c.writes || c.redirects.all { it == "/dev/null" || it.all(Char::isDigit) }
        val written = c.words.all { ShellText.MARK !in it && !it.startsWith(ShellText.VAR) }
        return quiet && written && c.words.none { it.startsWith("--output") } && !c.braces && c.substitutions.isEmpty() &&
            (name in LOOKS || c.words.getOrNull(1)?.let { it in FIRST_WORDS[name].orEmpty() } == true)
    }
}
