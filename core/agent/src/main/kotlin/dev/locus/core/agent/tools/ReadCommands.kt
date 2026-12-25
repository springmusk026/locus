package dev.locus.core.agent.tools

import dev.locus.core.agent.ShellLexer
import dev.locus.core.agent.ShellText
import dev.locus.core.agent.SimpleCommand

/**
 * Recognises shell commands that only look at a machine (status, logs, listings), for the ops helper and
 * [dev.locus.core.agent.CommandSteps]. Anything it doesn't recognise counts as possibly changing something, so it
 * asks. The line is read as the shell reads it ([ShellLexer]), and every command in it must be one of
 * [PLAIN] or pass its program's own check of its arguments ([ReadArguments]), which must be written out: braces the
 * shell turns into more words (`{a,b}`, `{1..5}`) don't pass there. A redirection that can write, a
 * substitution, a leading assignment or a line that can't be read never passes.
 */
object ReadCommands {
    /** Programs that only look, whatever their arguments. */
    private val PLAIN = setOf(
        "ls", "cat", "head", "tail", "grep", "egrep", "fgrep", "zgrep", "df", "du", "free", "uptime", "uname", "whoami", "id",
        "ps", "pgrep", "pstree", "which", "whereis", "stat", "wc", "lsblk", "lscpu", "netstat",
        "printenv", "echo", "pwd", "md5sum", "sha1sum", "sha256sum", "w", "who", "last", "vmstat", "iostat", "nproc",
        "cut", "jq", "readlink", "realpath", "basename", "dirname", "test", "true", "getent",
    )

    /** Where a program named by its path is the system's own (`/usr/bin/df`, not `./df`). */
    private val SYSTEM_FOLDERS = setOf("/bin", "/sbin", "/usr/bin", "/usr/sbin", "/usr/local/bin", "/usr/local/sbin", "/opt/homebrew/bin")

    fun isReadOnly(command: String): Boolean {
        val commands = ShellLexer(command).commands().orEmpty()
        return commands.isNotEmpty() && commands.all(::reads)
    }

    private fun reads(c: SimpleCommand): Boolean {
        val program = c.words.firstOrNull()?.let(::systemProgram)
        val args = c.words.drop(1)
        val plainInput = !c.writes && c.redirects.none { ShellText.MARK in it || it.startsWith("/dev/") && it != "/dev/null" }
        return plainInput && (c.words + c.redirects).none(ASSIGNS::containsMatchIn) && args.none { ShellText.MARK in it } && (program in PLAIN || ReadArguments.CHECKS[program]?.let { !c.braces && written(args) && it(args) } == true)
    }

    /**
     * The options among [args] are written out: none is put together with a variable. That is a word with one that
     * starts with a dash (`-$X`), a dash or plus straight after a variable, which may be empty or end in a space
     * (`$X-o`, `$'-o'`, `a${IFS}-o`), one in what `${X:-…}` stands for, or a character written as a code (`$'\x2do'`).
     */
    private fun written(args: List<String>) = args.none { a ->
        ShellText.VAR in a && (a.startsWith("-") || SPACES.containsMatchIn(a) || JOINED.containsMatchIn(a) || STANDS_FOR.findAll(a).any { m -> m.groupValues[1].any { it in "-+\\" } })
    }

    /** `${X:=value}` sets a variable that a later command may use as an option. */
    private val ASSIGNS = Regex("${ShellText.VAR}\\$\\{\\w+(?:\\[[^\\]]*\\])?:?=")

    /** Variables the shell itself sets to something with a space, which splits an unquoted word in two. */
    private val SPACES = Regex("${ShellText.VAR}\\$\\{?(?:IFS|PS[0-9])")

    /** A variable with a dash, a plus or a backslash straight after it. */
    private val JOINED = Regex("${ShellText.VAR}\\$(?:\\{[^}]*\\}+|[@*#?!$]|\\w*)[-+\\\\]")

    /** What follows the name and operator in `${X:-…}`, `${X/a/…}` and the like. */
    private val STANDS_FOR = Regex("${ShellText.VAR}\\$\\{[!#]?\\w*(?:\\[[^\\]]*\\])?(?::?[-=+?])?([^}]*)")

    private fun systemProgram(word: String): String? =
        word.substringAfterLast('/').takeIf { '/' !in word || word.substringBeforeLast('/') in SYSTEM_FOLDERS }
}
