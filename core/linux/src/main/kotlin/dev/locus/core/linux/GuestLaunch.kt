package dev.locus.core.linux

/**
 * Every way Locus starts a program in Linux, built from one proot command line, so the agent's
 * commands, local MCP servers and the interactive terminal get exactly the same isolation flags
 * ([ProotArgs.build]: `/proc` hiding and the binder shadows from docs/design/linux-isolation.md).
 * Kept free of Android so the parity can be unit tested.
 */
internal class GuestLaunch(
    private val paths: ProotArgs.Paths,
    private val fakeProc: List<String>,
    private val hiddenPids: Collection<Int>,
    private val hiddenDevices: Collection<String>,
    /** What a program built for Android needs ([AndroidPrograms]); none for every other launch. */
    private val androidFiles: List<String> = emptyList(),
) {
    /** proot's options for a program starting in [cwd] (a path inside Linux). */
    fun proot(cwd: String): List<String> = ProotArgs.build(paths, cwd, fakeProc, hiddenPids, hiddenDevices, androidFiles)

    /** `/bin/sh -c` [command]: run_command, services, git tools and local MCP servers. */
    fun command(command: String, cwd: String): List<String> = proot(cwd) + listOf("/bin/sh", "-c", command)

    /**
     * [command] in [cwd] with [extra] variables for the program in Linux, on top of proot's own [base]
     * (docs/design/linux-isolation.md, "Variables for programs in Linux"). Variables set on a process
     * are seen by Android's loader and by proot itself, both running as Locus outside the sandbox, so
     * `LD_PRELOAD` there would load a library from the workspace into proot (#538). So the caller's
     * variables never go on proot under their own names: each value travels in a carrier named
     * `LOCUS_GUEST_<n>`, which neither reads, and a first shell in Linux exports each under its real name,
     * drops the carriers and `exec`s `/bin/sh -c` [command], which starts with them exactly as if they'd
     * been in its environment. Values are never parsed by a shell. A name that isn't a shell identifier,
     * or one in [base], is dropped.
     */
    fun piped(command: String, cwd: String, extra: Map<String, String>, base: Map<String, String>): Piped {
        val names = extra.keys.filter { NAME.matches(it) && it !in base && !it.startsWith(CARRIER) }
        if (names.isEmpty()) return Piped(command(command, cwd), base)
        val carriers = names.indices.associate { i -> "$CARRIER$i" to extra.getValue(names[i]) }
        val script = names.indices.joinToString("") { i -> "command export ${names[i]}=\"\$$CARRIER$i\" 2>/dev/null; unset $CARRIER$i; " } +
            "exec /bin/sh -c \"\$1\""
        return Piped(proot(cwd) + listOf("/bin/sh", "-c", script, "/bin/sh", command), base + carriers)
    }

    /** A program for [startPiped][LinuxEnvironment.startPiped]: proot's command line and the only environment proot gets. */
    data class Piped(val argv: List<String>, val environment: Map<String, String>)

    /**
     * The terminal's login shell in [cwd]: bash when the user installed it (`apk add bash`), otherwise
     * BusyBox's sh. `-l` reads /etc/profile, so PS1 and the user's ~/.profile apply.
     */
    fun loginShell(cwd: String, hasBash: Boolean): List<String> =
        proot(cwd) + if (hasBash) listOf("/bin/bash", "-l") else listOf("/bin/sh", "-l")

    companion object {
        /** The prefix of the variables that carry a guest program's own values past proot ([piped]); inert outside the shell. */
        const val CARRIER = "LOCUS_GUEST_"

        private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        /**
         * The terminal's environment: the agent's (proot's loader and library paths, HOME, PATH, TZ…)
         * with a terminal type that full-screen programs understand. Nothing is added that agent
         * commands don't get, apart from the two terminal variables.
         */
        fun terminalEnvironment(base: Map<String, String>): Map<String, String> =
            base + mapOf("TERM" to "xterm-256color", "COLORTERM" to "truecolor")
    }
}

/** How to start the terminal's shell: [argv] with argv[0] = [executable], in host directory [hostCwd]. */
data class TerminalLaunch(
    val executable: String,
    val argv: List<String>,
    val environment: Map<String, String>,
    val hostCwd: String,
)
