package dev.locus.core.agent

/**
 * Whether a `git` command reaches the network, for [NetworkCommand]: a subcommand that fetches or
 * publishes (`git push`, `git -C repo fetch`). git's own options before the subcommand are read exactly;
 * any other one may take the next word as its value, so the subcommand can't be told and it counts as
 * reaching the network. Settings that run a program or change where git connects (`-c core.sshCommand=…`,
 * `-c alias.x='!…'`, `--config-env=core.pager=…`, `git config core.fsmonitor …`, [RUNNING_KEYS]), `--exec-path`,
 * and subcommands that run one they're given (`rebase -x`, `bisect run`, `grep -O`, `submodule foreach`) make
 * it a command Locus can't read. Other settings (`-c color.ui=always`), harmless values of those keys
 * (`-c core.pager=cat`, `-c diff.noprefix=true`), reading config (`git config --get`, `git config remote.origin.url`)
 * are local, and so are `git remote -v`, `git remote get-url`, `git remote add` and `set-url` (local config:
 * the fetch or push that follows is caught) and `git submodule status`.
 */
internal object GitCommand {
    fun reach(args: List<String>): NetworkCommand.Reach? {
        val at = subcommandAt(args)
        val sub = at?.let { args.getOrNull(it) }
        val rest = at?.let { args.drop(it + 1) }.orEmpty()
        return when {
            // A setting that runs a program: unreadable, unless the subcommand fetches or publishes anyway (`git -c http.x=y pull`).
            at == null -> looseSubcommand(args)?.let { (s, r) -> subcommand(s, r) }?.takeIf { it.label != null } ?: NetworkCommand.UNREADABLE
            at < 0 -> NetworkCommand.Reach("git")
            sub == null -> null
            else -> subcommand(sub, rest)
        }
    }

    /**
     * The subcommand and the words after it, read past every option before it (`-c` and git's valued options
     * with their values), whatever the options do; null when there is none.
     */
    private fun looseSubcommand(args: List<String>): Pair<String, List<String>>? {
        var i = 0
        while (i < args.size && args[i].startsWith("-")) {
            val a = args[i]
            i += if (a == "-c" || a == "--config-env" || a in VALUED) 2 else 1
        }
        return args.getOrNull(i)?.let { it to args.drop(i + 1) }
    }

    /** Where git's subcommand is in [args], or null when the options before it can't be read. */
    fun subcommandIndex(args: List<String>): Int? = subcommandAt(args)?.takeIf { it >= 0 }

    private fun subcommand(sub: String, rest: List<String>): NetworkCommand.Reach? = when {
        runsProgram(sub, rest) -> NetworkCommand.UNREADABLE
        sub == "remote" -> NetworkCommand.Reach("git remote").takeIf { remoteReaches(rest) }
        sub == "submodule" -> NetworkCommand.Reach("git submodule").takeIf { rest.firstOrNull { !it.startsWith("-") } !in LOCAL_SUBMODULE }
        sub == "lfs" -> Subcommands.nested("git", sub, rest)?.let { NetworkCommand.Reach("git lfs $it") }
        sub in FETCHING -> NetworkCommand.Reach("git $sub")
        else -> null
    }

    /**
     * `git remote` with no subcommand, `get-url`, `rename`, `remove`, `set-url`, `add` and `show` without a
     * name only read or change local config; `add -f`, `show <name>` (without `-n`) and `set-head -a` ask the
     * remote, and `update` and `prune` connect.
     */
    private fun remoteReaches(rest: List<String>): Boolean {
        val plain = rest.filter { !it.startsWith("-") }
        return when (plain.firstOrNull()) {
            null, "get-url", "rename", "remove", "rm", "set-branches", "set-url" -> false
            "add" -> rest.any { it == "-f" || it == "--fetch" }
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
            // `--config-env` takes the value from a variable, which isn't seen.
            value == null || runs(value.substringBefore('='), value.substringAfter('=', "true").takeUnless { a.startsWith("--config-env") }) -> null
            attached == null -> 2
            else -> 1
        }
    }

    /**
     * Whether setting [key] to [value] runs a program or changes where git connects ([RUNNING_KEYS]); a pager or
     * editor that runs nothing else ([RunnerVars.harmlessPager]) and diff settings that only change the output
     * don't. A key given without `=` is true. Null [value]: it comes from elsewhere.
     */
    private fun runs(key: String, value: String?): Boolean {
        val k = key.lowercase()
        val harmless = when {
            value == null -> false
            k in PAGER_KEYS -> RunnerVars.harmlessPager(value)
            k.startsWith("pager.") -> value in BOOLEANS || RunnerVars.harmlessPager(value)
            else -> k in OUTPUT_KEYS
        }
        return RUNNING_KEYS.matches(k) && !harmless
    }

    /**
     * `git config` setting a key that runs a program, or opening the editor (`-e`); reading one (`--get`,
     * `--list`, `get`, or a key alone: `git config remote.origin.url`) is local.
     */
    private fun configSets(rest: List<String>): Boolean {
        val plain = rest.filterIndexed { i, a -> !a.startsWith("-") && rest.getOrNull(i - 1) !in CONFIG_VALUED }
        val sub = plain.firstOrNull()?.takeIf { it in CONFIG_SUBCOMMANDS }
        val words = if (sub != null) plain.drop(1) else plain
        val reads = rest.any { it in CONFIG_READS } || sub == "get" || sub == "list" || words.size == 1 && rest.none { it in CONFIG_WRITES }
        val key = words.firstOrNull()
        val edits = rest.any { it == "-e" || it == "--edit" } || sub == "edit"
        return edits || !reads && key != null && runs(key, words.getOrNull(1) ?: "true")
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

    /** `git config` options that take the next word as their value. */
    private val CONFIG_VALUED = setOf("-f", "--file", "--blob", "--type", "--default", "--comment", "--value")

    /** `git config` options that write even with a key alone. */
    private val CONFIG_WRITES = setOf("--add", "--replace-all", "--rename-section", "--remove-section")

    /** git 2.46's `git config <subcommand>`. */
    private val CONFIG_SUBCOMMANDS = setOf("get", "set", "unset", "list", "edit", "rename-section", "remove-section")

    private val PAGER_KEYS = setOf("core.pager", "core.editor", "sequence.editor")
    private val BOOLEANS = setOf("true", "false", "yes", "no", "on", "off", "1", "0")

    /** diff settings that only change what diff prints (unlike `diff.external` or a driver's `diff.<name>.command`). */
    private val OUTPUT_KEYS = setOf(
        "diff.noprefix", "diff.mnemonicprefix", "diff.renames", "diff.algorithm", "diff.context", "diff.interhunkcontext", "diff.colormoved",
        "diff.colormovedws", "diff.relative", "diff.statgraphwidth", "diff.suppressblankempty", "diff.indentheuristic", "diff.ignoresubmodules",
        "diff.submodule", "diff.dirstat", "diff.renamelimit", "diff.autorefreshindex", "diff.orderfile", "diff.statnamewidth", "diff.wserrorhighlight",
    )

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
