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

    /**
     * What a shell replaces, runs, groups or reads as input: refused wherever it stands, also where it would mean
     * nothing. Shells disagree on some of it (`((`, here-documents), and a check costs less than being wrong.
     */
    private const val SPECIAL = "\$`\\{}()<"

    /** Output thrown away, or one stream joined to the other: the only redirections that can't write a file. */
    private val QUIET = Regex("(?<![^ \t])(?:[12]?>>? ?/dev/null|2>&1|1>&2)(?=[ \t\n;|&]|$)")

    /** Whether every command of [line] is one of these, and nothing in it is hidden, substituted or written to a file. */
    fun plain(line: String): Boolean {
        val rest = line.replace(QUIET, "")
        val readable = rest.none { it in SPECIAL || it == '>' || (it.isISOControl() && it != '\n' && it != '\t') } && NetworkCommand.reach(line) == null
        val commands = if (readable) ShellLexer(line, 0).commands() else null
        return !commands.isNullOrEmpty() && commands.all { it.words.firstOrNull() in LOOKS }
    }
}
