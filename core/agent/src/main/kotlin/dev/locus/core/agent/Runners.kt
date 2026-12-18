package dev.locus.core.agent

/**
 * Builtins and programs that run text or a command Locus doesn't read, for [NetworkCommand]: they count
 * as commands it can't read, except their plain forms: `source` or `.` of a file in the workspace (as
 * `sh file` would run it), and the forms that only list (`crontab -l`, `tmux ls`, `screen -ls`).
 */
internal object Runners {
    /**
     * Programs that run another command in a way Locus doesn't read: as a string (`watch`, `su -c`,
     * `script -c`), from options of their own (`flock`, `chrt`, `start-stop-daemon`), or later (`at`, `entr`).
     */
    val NAMES = setOf(
        "watch", "flock", "taskset", "chrt", "setuidgid", "envuidgid", "chpst", "softlimit", "setlock", "linux32", "linux64", "setarch",
        "script", "su", "runuser", "pkexec", "sg", "newgrp", "start-stop-daemon", "tcpsvd", "udpsvd", "unshare", "nsenter", "firejail",
        "bwrap", "parallel", "sem", "run-parts", "entr", "systemd-run", "chroot", "fakeroot", "strace", "ltrace", "gdb", "valgrind",
        "expect", "prlimit", "direnv", "tmux", "screen", "dtach", "ssh-agent", "dbus-run-session", "xvfb-run", "eatmydata", "nocache",
        "cpulimit", "chronic", "ifne", "rlwrap", "daemonize", "at", "batch", "crontab",
    )

    /** Builtins that set variables, checked for ones that run a program ([ShellWrappers.declaresRunner]). */
    val DECLARE = setOf("export", "declare", "typeset", "local", "readonly")

    fun reach(name: String, args: List<String>): NetworkCommand.Reach? = when (name) {
        in DECLARE -> NetworkCommand.UNREADABLE.takeIf { args.any(ShellWrappers::declaresRunner) }
        else -> NetworkCommand.UNREADABLE.takeUnless { readable(name, args) }
    }

    private fun readable(name: String, args: List<String>): Boolean = when (name) {
        "source", "." -> args.firstOrNull()?.let(::plainFile) == true
        "crontab" -> "-l" in args && args.filterIndexed { i, a -> a != "-l" && a != "-u" && args.getOrNull(i - 1) != "-u" }.isEmpty()
        // tmux runs `#(…)` in a format, and `\;` chains another tmux command.
        "tmux" -> args.firstOrNull() in TMUX_LISTS && args.none { it.endsWith(";") || "#(" in it }
        "screen" -> args.size == 1 && args[0] in SCREEN_LISTS
        else -> false
    }

    /**
     * A file named as written: letters, digits and `._+@/~-` only (no variable, glob, substitution, space
     * or URL). Read lexically (`//`, `/./` and `..` resolved), it must not be a device, a process's files or
     * the input (`/dev`, `/proc`, `/sys`, an `fd/` folder, `stdin`), climb above where it starts, or be in
     * another user's home (`~other/…`).
     */
    private fun plainFile(word: String): Boolean {
        val path = normal(word)
        return PLAIN_FILE.matches(word) && path != null && !word.startsWith("-") && !(word.startsWith("~") && !word.startsWith("~/")) &&
            SPECIAL.none { path.startsWith(it) } && "fd/" !in path && "stdin" !in path
    }

    /** [word] with `//`, `.` and `..` resolved; null when `..` climbs above its start (or the root). */
    private fun normal(word: String): String? {
        val parts = ArrayDeque<String>()
        var climbs = false
        word.split('/').filter { it.isNotEmpty() && it != "." }.forEach { part ->
            if (part != "..") parts.addLast(part) else if (parts.isEmpty()) climbs = true else parts.removeLast()
        }
        val lead = if (word.startsWith("/")) "/" else ""
        return (lead + parts.joinToString("/")).takeUnless { climbs }
    }

    private val PLAIN_FILE = Regex("[A-Za-z0-9._+@/~-]+")
    private val SPECIAL = listOf("/dev", "/proc", "/sys")

    private val TMUX_LISTS = setOf(
        "ls", "list-sessions", "list-windows", "lsw", "list-panes", "lsp", "list-clients", "lsc", "list-buffers", "lsb", "has-session", "has", "-V",
    )

    private val SCREEN_LISTS = setOf("-ls", "-list")
}
