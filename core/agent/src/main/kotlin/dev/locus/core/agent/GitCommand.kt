package dev.locus.core.agent

/**
 * Whether a `git` command reaches the network, for [NetworkCommand]: a subcommand that fetches or
 * publishes (`git push`, `git -C repo fetch`). git's own options before the subcommand are read exactly;
 * any other one may take the next word as its value, so the subcommand can't be told and it counts as
 * reaching the network. Settings that run a program (`-c core.sshCommand=…`, `-c alias.x='!…'`,
 * `--config-env`, `--exec-path`, `git config core.fsmonitor …`) and subcommands that run one they're given
 * (`rebase -x`, `bisect run`, `grep -O`) make it a command Locus can't read.
 */
internal object GitCommand {
    fun reach(args: List<String>): NetworkCommand.Reach? {
        val at = subcommandAt(args)
        val sub = at?.let { args.getOrNull(it) }
        val rest = at?.let { args.drop(it + 1) }.orEmpty()
        return when {
            at == null -> NetworkCommand.UNREADABLE
            at < 0 -> NetworkCommand.Reach("git")
            sub == null -> null
            runsProgram(sub, rest) -> NetworkCommand.UNREADABLE
            sub in FETCHING -> NetworkCommand.Reach("git $sub")
            else -> null
        }
    }

    /**
     * Where the subcommand is in [args] (its size when there is none), -1 when an option before it isn't
     * one Locus knows, or null when an option there runs a program.
     */
    private fun subcommandAt(args: List<String>): Int? {
        var i = 0
        var at: Int? = UNDECIDED
        while (at == UNDECIDED) {
            val a = args.getOrNull(i)
            at = when {
                a == null || !a.startsWith("-") -> i
                a.startsWith("-c") || a.startsWith("--config-env") || a.startsWith("--exec-path") -> null
                a in FLAGS -> UNDECIDED.also { i++ }
                a in VALUED -> UNDECIDED.also { i += 2 }
                VALUED.any { a.startsWith("$it=") } -> UNDECIDED.also { i++ }
                else -> -1
            }
        }
        return at
    }

    private fun runsProgram(sub: String, rest: List<String>): Boolean = when (sub) {
        "config" -> rest.any { RUNNING_KEYS.matches(it.lowercase()) }
        "rebase" -> rest.any { it == "-x" || it.startsWith("--exec") }
        "bisect" -> rest.firstOrNull() == "run"
        "difftool" -> rest.any { it == "-x" || it.startsWith("--extcmd") }
        "grep" -> rest.any { it.startsWith("--open-files-in-pager") || it.startsWith("-") && !it.startsWith("--") && 'O' in it }
        else -> sub in RUNNING_SUBCOMMANDS
    }

    private const val UNDECIDED = -2

    /** git's options before the subcommand that take no value. */
    private val FLAGS = setOf(
        "--no-pager", "-P", "-p", "--paginate", "--bare", "--no-replace-objects", "--literal-pathspecs", "--glob-pathspecs",
        "--noglob-pathspecs", "--icase-pathspecs", "--no-optional-locks", "--no-advice", "--no-lazy-fetch", "--version", "--help", "-v", "-h",
    )

    /** git's options before the subcommand that take one: in the next word, or after `=` for the long ones. */
    private val VALUED = setOf("-C", "--git-dir", "--work-tree", "--namespace", "--super-prefix")

    private val FETCHING = CommandSafety.FETCHING_SUBCOMMANDS["git"].orEmpty() +
        setOf("send-email", "send-pack", "fetch-pack", "http-fetch", "http-push", "daemon", "request-pull", "svn", "p4", "archimport", "cvsimport")

    /** Subcommands that run a program the user configures or names on their own. */
    private val RUNNING_SUBCOMMANDS = setOf("filter-branch", "mergetool", "instaweb", "web--browse")

    /**
     * Config keys whose value is a program git runs (`core.sshCommand`, `alias.x='!…'`, diff and merge
     * drivers, credential helpers), a file of more settings, or where git connects (`http.proxy`, `url.*`).
     */
    private val RUNNING_KEYS = Regex(
        "(alias|diff|merge|filter|credential|gpg|pager|include|includeif|http|url|remote|uploadpack|instaweb|browser|web|difftool|" +
            "mergetool|man|tar|protocol|sendemail|submodule|ssh)\\..*|" +
            "core\\.(sshcommand|fsmonitor|pager|editor|hookspath|askpass|gitproxy)|sequence\\.editor|interactive\\.difffilter|init\\.templatedir",
    )
}
