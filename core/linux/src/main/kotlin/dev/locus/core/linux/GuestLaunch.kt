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
) {
    /** proot's options for a program starting in [cwd] (a path inside Linux). */
    fun proot(cwd: String): List<String> = ProotArgs.build(paths, cwd, fakeProc, hiddenPids, hiddenDevices)

    /** `/bin/sh -c` [command]: run_command, services, git tools and local MCP servers. */
    fun command(command: String, cwd: String): List<String> = proot(cwd) + listOf("/bin/sh", "-c", command)

    /**
     * [command] in [cwd] with [extra] variables for the program in Linux, on top of proot's own [base]
     * (docs/design/linux-isolation.md, "Variables for programs in Linux"). Variables set on a process
     * are seen by Android's loader and by proot itself, both running as Locus outside the sandbox, so
     * `LD_PRELOAD` there would load a library from the workspace into proot. So the caller's variables
     * never go on proot: they travel as one shell-quoted script in [GUEST_ENV], which the guest's shell
     * runs and then unsets. A name that isn't a shell identifier, or one in [base], is dropped.
     */
    fun piped(command: String, cwd: String, extra: Map<String, String>, base: Map<String, String>): Piped {
        val exports = guestExports(extra, base)
        val line = if (exports == null) command else "eval \"\$$GUEST_ENV\"; unset $GUEST_ENV; $command"
        return Piped(command(line, cwd), if (exports == null) base else base + (GUEST_ENV to exports))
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
        /** The one variable proot gets for a guest program's own variables ([piped]); Locus's own name, inert outside the shell. */
        const val GUEST_ENV = "LOCUS_GUEST_ENV"

        private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        /** `export NAME='value'` lines for [extra], or null when none is left after dropping bad names and [base]'s. */
        internal fun guestExports(extra: Map<String, String>, base: Map<String, String>): String? =
            extra.filterKeys { NAME.matches(it) && it !in base && it != GUEST_ENV }
                .entries.joinToString("\n") { (k, v) -> "export $k='" + v.replace("'", "'\\''") + "'" }
                .ifEmpty { null }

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
