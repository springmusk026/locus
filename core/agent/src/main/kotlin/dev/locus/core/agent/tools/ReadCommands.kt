package dev.locus.core.agent.tools

import dev.locus.core.agent.ShellLexer
import dev.locus.core.agent.ShellText
import dev.locus.core.agent.SimpleCommand

/**
 * Recognises shell commands that only look at a machine (status, logs, listings), for the ops helper and
 * [dev.locus.core.agent.CommandSteps]. Anything it doesn't recognise counts as possibly changing something, so it
 * asks. The line is read as the shell reads it ([ShellLexer]), and every command in it must be one of
 * [PLAIN] or pass its program's own check of its arguments ([ReadArguments]). A redirection that can write, a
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

    /** `{-o,f}`, `{f,-o}`: braces the shell turns into words that are options. */
    private val BRACED_OPTION = Regex("\\{-|,-")

    fun isReadOnly(command: String): Boolean {
        val commands = ShellLexer(command).commands().orEmpty()
        return commands.isNotEmpty() && commands.all(::reads)
    }

    private fun reads(c: SimpleCommand): Boolean {
        val program = c.words.firstOrNull()?.let(::systemProgram)
        val args = c.words.drop(1)
        val plainInput = !c.writes && c.redirects.none { ShellText.MARK in it || it.startsWith("/dev/") && it != "/dev/null" }
        return plainInput && args.none { ShellText.MARK in it } && (program in PLAIN || ReadArguments.CHECKS[program]?.let { written(args) && it(args) } == true)
    }

    /** The options among [args] are written out: none comes from braces or a variable (`-$X`, `$'-o'`). */
    private fun written(args: List<String>) = args.none { a ->
        BRACED_OPTION.containsMatchIn(a) || ShellText.VAR in a && (a.startsWith("-") || a.startsWith("${ShellText.VAR}$-"))
    }

    private fun systemProgram(word: String): String? =
        word.substringAfterLast('/').takeIf { '/' !in word || word.substringBeforeLast('/') in SYSTEM_FOLDERS }
}
