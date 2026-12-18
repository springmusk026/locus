package dev.locus.core.agent

/**
 * Whether a `git` command reaches the network, for [NetworkCommand]: a subcommand that fetches or
 * publishes (`git push`, `git -C repo fetch`). git's own options before the subcommand are read exactly;
 * any other one may take the next word as its value, so the subcommand can't be told and it counts as
 * reaching the network. Settings that run a program or change where git connects (`-c core.sshCommand=…`,
 * `-c alias.x='!…'`, `--config-env=core.pager=…`, `git config core.fsmonitor …`, [RUNNING_KEYS]), `--exec-path`,
 * and subcommands that run one they're given (`rebase -x`, `bisect run`, `grep -O`, `submodule foreach`) make
 * it a command Locus can't read. Other settings (`-c color.ui=always`) and reading config (`git config --get`)
 * are local, and so are `git remote -v`, `git remote get-url` and `git submodule status`.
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
            else -> subcommand(sub, rest)
        }
    }

    private fun subcommand(sub: String, rest: List<String>): NetworkCommand.Reach? = when {
        runsProgram(sub, rest) -> NetworkCommand.UNREADABLE
        sub == "remote" -> NetworkCommand.Reach("git remote").takeIf { remoteReaches(rest) }
        sub == "submodule" -> NetworkCommand.Reach("git submodule").takeIf { rest.firstOrNull { !it.startsWith("-") } !in LOCAL_SUBMODULE }
        sub in FETCHING -> NetworkCommand.Reach("git $sub")
        else -> null
    }

    /**
     * `git remote` with no subcommand, `get-url`, `rename`, `remove` and `show` without a name only read or
     * change local config; `show <name>` (without `-n`) and `set-head -a` ask the remote, and `add`,
     * `set-url`, `update` and `prune` connect or set where git connects.
     */
    private fun remoteReaches(rest: List<String>): Boolean {
        val plain = rest.filter { !it.startsWith("-") }
        return when (plain.firstOrNull()) {
            null, "get-url", "rename", "remove", "rm", "set-branches" -> false
            "show" -> plain.size > 1 && "-n" !in rest
            "set-head" -> rest.any { it == "-a" || it == "--auto" }
            else -> true
        }
    }

    private fun isConfig(a: String) = a.startsWith("-c") || a.startsWith("--config-env")

    /** `-c key=value`, `-ckey=value`, `--config-env=key=VAR`: how many words it takes, or null when [RUNNING_KEYS] has its key. */
    private fun configOption(a: String, next: String?): Int? {
        val attached = when {
            a == "-c" || a == "--config-env" -> null
            a.startsWith("--config-env=") -> a.substringAfter('=')
            else -> a.drop(2)
        }
        val value = attached ?: next
        return when {
            value == null || RUNNING_KEYS.matches(value.substringBefore('=').lowercase()) -> null
            attached == null -> 2
            else -> 1
        }
    }

    /** `git config` setting a key that runs a program; reading one (`--get`, `--list`, `get`) is local. */
    private fun configSets(rest: List<String>): Boolean {
        val reads = rest.any { it in CONFIG_READS } || rest.firstOrNull { !it.startsWith("-") } in setOf("get", "list")
        return !reads && rest.any { RUNNING_KEYS.matches(it.lowercase()) }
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
                isConfig(a) -> configOption(a, args.getOrNull(i + 1))?.let { i += it; UNDECIDED }
                a.startsWith("--exec-path") -> null
                a in FLAGS || VALUED.any { a.startsWith("$it=") } -> UNDECIDED.also { i++ }
                a in VALUED -> UNDECIDED.also { i += 2 }
                else -> -1
            }
        }
        return at
    }

    private fun runsProgram(sub: String, rest: List<String>): Boolean = when (sub) {
        "config" -> configSets(rest)
        "submodule" -> rest.firstOrNull { !it.startsWith("-") } == "foreach"
        "rebase" -> rest.any { it == "-x" || it.startsWith("--exec") }
        "bisect" -> rest.firstOrNull() == "run"
        "difftool" -> rest.any { it == "-x" || it.startsWith("--extcmd") }
        "grep" -> rest.any { it.startsWith("--open-files-in-pager") || it.startsWith("-") && !it.startsWith("--") && 'O' in it }
        else -> sub in RUNNING_SUBCOMMANDS
    }

    private const val UNDECIDED = -2

    private val CONFIG_READS = setOf("--get", "--get-all", "--get-regexp", "--get-urlmatch", "--get-color", "--get-colorbool", "--list", "-l")

    /** `git submodule` subcommands that stay local (none is `status`). */
    private val LOCAL_SUBMODULE = setOf(null, "status", "summary", "deinit", "absorbgitdirs", "set-branch")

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
