package dev.locus.core.agent

/**
 * Where a command or process substitution's output (`$(…)`, backticks, `<(…)`) decides what runs, for
 * [NetworkCommand]. Its own command is read on its own ([ShellLexer]); what it prints isn't known. That is
 * unreadable where the program goes (`$(which curl) x`, read as the program word), where a subcommand goes
 * (`git $(echo push)`), in an option's name (`npm --$(x) test`), and, unquoted, anywhere before the subcommand
 * (`git -C $(echo . push) status`: the shell splits it into words, which may be the subcommand). It is also
 * unreadable anywhere among the arguments of a program whose arguments can be code or a program to run
 * (interpreters, shells, awk, sed, sqlite3, vim, `find`, and, as an unquoted word of its own, tar, zip, rg,
 * sort, go, make and rsync: `tar czf out.tgz $(cat list)`, not `tar czf backup-$(date +%F).tgz src`). Anywhere else it is data, and the command is judged by its subcommand: `git push origin "$(git
 * branch --show-current)"` reaches the network, `git diff $(git merge-base HEAD main)` and `eslint $(git
 * diff --name-only)` are local. An unquoted substitution after the subcommand can still print an option;
 * that isn't seen.
 */
internal object Substitutions {
    fun decide(name: String, args: List<String>): Boolean = when {
        args.none { ShellText.MARK in it } -> false
        name in CODE || name in InlineCode.NAMES || name in Interpreters.NAMES || name in Shells.NAMES -> true
        name in ProgramOptions.NAMES && args.any { it.startsWith(ShellText.SPLIT_MARK) } -> true
        args.any(::optionName) -> true
        else -> beforeSubcommand(name, args)
    }

    /** `--$(x)=1`, `-$(x)`: the substitution is the option's name; `-j$(nproc)` and `--jobs=$(nproc)` are a value. */
    private fun optionName(a: String): Boolean = when {
        a.startsWith("--") -> ShellText.MARK in a.substringBefore('=')
        else -> a.startsWith("-") && a.indexOf(ShellText.MARK) == 1
    }

    /** For a program with subcommands: the substitution is the subcommand, or an unquoted one comes before it. */
    private fun beforeSubcommand(name: String, args: List<String>): Boolean {
        val subcommands = name == "git" || Subcommands.fetching(name).isNotEmpty() || name in PackageRunners.NAMES || name in ScriptRunners.NAMES
        val at = if (name == "git") GitCommand.subcommandIndex(args) else Subcommands.at(name, args)
        // Options Locus can't read before the subcommand: any unquoted substitution may be it.
        val before = if (at == null) args else args.take(at)
        return subcommands && (at != null && args.getOrNull(at)?.let { ShellText.MARK in it } == true || before.any { ShellText.SPLIT_MARK in it })
    }

    /** Programs whose arguments can be code or a program to run, besides interpreters, shells and [InlineCode]'s. */
    private val CODE = setOf("find", "xargs", "parallel", "watch")
}
