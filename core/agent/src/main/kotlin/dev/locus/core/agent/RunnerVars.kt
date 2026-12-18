package dev.locus.core.agent

/**
 * Environment variables that change what a command runs or where it connects, for [ShellWrappers]: set
 * before a command (`GIT_SSH_COMMAND='nc h 1' git status`) or exported, they run what they say where the
 * command doesn't show it, so the command counts as one Locus can't read. Pagers and editors set to a
 * harmless program (`GIT_PAGER=cat`, `EDITOR=true`), `NODE_OPTIONS` that only tunes node, JVM options without
 * an agent, and every other variable (`LANG=C`, `NO_COLOR=1`, `CI=1`) leave the command readable.
 */
internal object RunnerVars {
    /** Whether setting [name] to [value] runs a program, loads code or a config file, or sends traffic through a proxy. */
    fun runs(name: String, value: String): Boolean = when {
        name in ALWAYS || name.startsWith("GIT_CONFIG") || proxy(name) -> true
        name in PAGERS -> !harmlessPager(value)
        name == "LESS" -> !SAFE_LESS_OPTIONS.matches(value.trim())
        // node and the JVM read quotes and backslashes in these themselves, which can hide an option (`"--import=…"`).
        (name == "NODE_OPTIONS" || name in JVM) && value.any { it in "\"'\\" } -> true
        // `-r./x` is `-r ./x`.
        name == "NODE_OPTIONS" -> value.split(Regex("\\s+")).any { it.substringBefore('=') in NODE_LOADS || it.startsWith("-r") && !it.startsWith("--") }
        name in JVM -> JVM_RUNS.containsMatchIn(value)
        else -> false
    }

    /**
     * A pager or editor that runs nothing else: nothing, `cat`, `true`, `:`, `more`, or `less` with options
     * that only change how it shows text (`-R`, `-FRX`, `--quit-if-one-screen`): not `-k` or `--lesskey…`,
     * which read key bindings that can set `LESSOPEN`, and not `+cmd`.
     */
    fun harmlessPager(value: String): Boolean = HARMLESS_PAGER.matches(value.trim())

    /** `http_proxy`, `HTTPS_PROXY`, `ALL_PROXY`, `npm_config_proxy`: traffic goes through another machine (`no_proxy` only exempts). */
    private fun proxy(name: String): Boolean = name.lowercase().let { it.endsWith("_proxy") && it != "no_proxy" }

    /** less's options that only change how it shows text: short letters in a bundle, or their long names. */
    private const val LESS_OPTION = "(-[RrFXSNnKiIMmqQcEe]+|--(RAW-CONTROL-CHARS|raw-control-chars|quit-if-one-screen|no-init|chop-long-lines|" +
        "LINE-NUMBERS|line-numbers|quit-on-intr|ignore-case|IGNORE-CASE|LONG-PROMPT|long-prompt|quiet|silent|QUIET|SILENT|clear-screen|" +
        "QUIT-AT-EOF|quit-at-eof))"

    private val HARMLESS_PAGER = Regex("(cat|true|:|more|less(\\s+$LESS_OPTION)*)?")

    /** `LESS` holds options less reads first. */
    private val SAFE_LESS_OPTIONS = Regex("($LESS_OPTION(\\s+$LESS_OPTION)*)?")

    /**
     * Variables whose value is a program something else runs, code a shell or loader reads, or where a
     * client finds its config (`HOME` and `XDG_CONFIG_HOME` for `.curlrc`, `CURL_HOME`, `WGETRC`).
     */
    private val ALWAYS = setOf(
        "GIT_SSH_COMMAND", "GIT_SSH", "GIT_PROXY_COMMAND", "GIT_EXTERNAL_DIFF", "GIT_ASKPASS", "SSH_ASKPASS", "GIT_EXEC_PATH",
        "GIT_TEMPLATE_DIR", "BROWSER", "BASH_ENV", "ENV", "LD_PRELOAD", "LD_AUDIT", "LD_LIBRARY_PATH", "PROMPT_COMMAND", "PERL5OPT",
        "RUBYOPT", "PYTHONSTARTUP", "LESSOPEN", "LESSCLOSE", "LESSKEY", "LESSKEYIN", "LESSKEY_SYSTEM", "LESSKEYIN_SYSTEM", "CURL_HOME", "WGETRC", "SYSTEM_WGETRC", "HOME", "XDG_CONFIG_HOME",
    )

    /** Variables that name a pager or an editor: harmless only with a [harmlessPager] value. */
    private val PAGERS = setOf("GIT_PAGER", "PAGER", "MANPAGER", "GIT_EDITOR", "GIT_SEQUENCE_EDITOR", "EDITOR", "VISUAL")

    /** node options that load code, read an env file, open the inspector, or import over the network. */
    private val NODE_LOADS = setOf(
        "-r", "--require", "--import", "--loader", "--experimental-loader", "--env-file", "--env-file-if-exists", "--inspect", "--inspect-brk",
        "--inspect-wait", "--experimental-network-imports", "--openssl-config",
    )

    private val JVM = setOf("JAVA_OPTS", "GRADLE_OPTS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "MAVEN_OPTS")

    /** JVM options that load an agent, run a command on a crash, or send traffic through a proxy. */
    private val JVM_RUNS = Regex("agent|OnOutOfMemoryError|OnError|proxy", RegexOption.IGNORE_CASE)
}
