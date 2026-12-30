package dev.locus.core.agent

/** Shells and `find -exec`, for [NetworkCommand]: the command they run is read in turn. */
internal object Shells {
    /** Shells whose `-c` string reads like a `/bin/sh` line, and [OTHERS], whose language doesn't. */
    val NAMES = setOf("sh", "bash", "rbash", "ash", "dash", "zsh", "ksh", "mksh", "fish", "tcsh", "csh") + setOf("pwsh", "powershell", "nu", "elvish", "xonsh")

    private val OTHERS = setOf("pwsh", "powershell", "nu", "elvish", "xonsh")

    /** A shell, or `find` with the commands its `-exec` runs. */
    fun read(name: String, args: List<String>, depth: Int, stdin: String?): NetworkCommand.Reach? =
        if (name == "find") find(args, depth) else shell(name, args, depth, stdin)

    /**
     * `sh -c '…'` (also `fish --command`) is read in turn; a shell with no script, or with `-s`, reads one from
     * its input: a here-document ([stdin]) is read in turn, anything else can't be read. PowerShell, nu,
     * elvish and xonsh aren't read: with any option or no script they can't be.
     */
    fun shell(name: String, args: List<String>, depth: Int, stdin: String?): NetworkCommand.Reach? {
        val flag = args.indexOfFirst(::commandFlag)
        return when {
            name in OTHERS -> NetworkCommand.UNREADABLE.takeIf { args.isEmpty() || args.any { it.startsWith("-") } }
            // The string's reading, local (null) included; no string at all can't be read.
            flag >= 0 -> commandString(args, flag).let { if (it == null) NetworkCommand.UNREADABLE else NetworkCommand.line(it, depth + 1) }
            !fromInput(args) && script(args) -> null
            stdin == null -> NetworkCommand.UNREADABLE
            else -> NetworkCommand.line(stdin, depth + 1)
        }
    }

    /** The command string in a shell's [args] (`-c x`, `-lc x`, `--command=x`), or null when there is none. */
    fun command(args: List<String>): String? = args.indexOfFirst(::commandFlag).takeIf { it >= 0 }?.let { commandString(args, it) }

    private fun commandFlag(a: String) = SHELL_C.matches(a) || a == "--command" || a.startsWith("--command=")

    /** `-s`, alone or in a bundle: the shell reads its script from its input. */
    private fun fromInput(args: List<String>) = args.any { it.startsWith("-") && !it.startsWith("--") && 's' in it }

    /** Whether a script file is named. */
    private fun script(args: List<String>) = args.withIndex().any { (i, a) -> !a.startsWith("-") && !a.startsWith("+") && args.getOrNull(i - 1) !in SHELL_VALUED }

    /** The command string the option at [flag] gives: `--command=x`, or the next plain word. */
    private fun commandString(args: List<String>, flag: Int): String? =
        args[flag].takeIf { it.startsWith("--command=") }?.substringAfter('=') ?: args.drop(flag + 1).firstOrNull { !it.startsWith("-") }

    /** `find … -exec prog … \;` runs prog. */
    fun find(args: List<String>, depth: Int): NetworkCommand.Reach? {
        val at = args.indexOfFirst { it in FIND_EXEC }
        return when {
            at < 0 -> null
            // Every command from here on is too deep to read, so reading the rest can't change the answer: it only
            // took minutes for a long line of `-exec find . -exec find . …`.
            depth >= NetworkCommand.MAX_DEPTH -> NetworkCommand.UNREADABLE
            else -> {
                val rest = args.drop(at + 1)
                NetworkCommand.best(listOf(NetworkCommand.program(rest.takeWhile { it != ";" && it != "+" }, depth + 1), find(rest, depth + 1)))
            }
        }
    }

    private val SHELL_C = Regex("-[A-Za-z]*c[A-Za-z]*")
    private val SHELL_VALUED = setOf("-o", "+o", "-O", "+O")
    private val FIND_EXEC = setOf("-exec", "-execdir", "-ok", "-okdir")
}
