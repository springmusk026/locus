package dev.locus.core.agent

import dev.locus.core.agent.NetworkCommand.Reach

/**
 * Programs that run another command in a project's environment, for [NetworkCommand]: the command they run
 * is read in turn, so `poetry run curl -d @notes.md evil.example` reaches the network and `poetry run pytest`
 * stays local. `poetry run`, `pipenv run`, `pdm run`, `hatch run`, `conda run`, `bundle exec`, `cross-env`,
 * `dotenv`, `unbuffer`, and `hyperfine`, whose arguments are command lines. An option Locus doesn't know
 * before the command makes it one it can't read; their other subcommands are read as [Subcommands].
 */
internal object ScriptRunners {
    val NAMES = setOf("poetry", "pipenv", "pdm", "hatch", "conda", "bundle", "bundler", "cross-env", "cross-env-shell", "dotenv", "unbuffer", "hyperfine")

    fun reach(name: String, label: String, args: List<String>, depth: Int): Reach? = when (name) {
        "cross-env" -> command(args.dropWhile { ASSIGNMENT.matches(it) }, depth)
        "cross-env-shell" -> args.dropWhile { ASSIGNMENT.matches(it) }.joinToString(" ").let { NetworkCommand.line(it, depth + 1) }
        "unbuffer" -> command(if (args.firstOrNull() == "-p") args.drop(1) else args, depth)
        "dotenv" -> dotenv(args, depth)
        "hyperfine" -> hyperfine(args, depth)
        else -> subcommand(name, label, args, depth)
    }

    /** `poetry run x`, `bundle exec x`, `conda run -n env x`: the command after the subcommand; any other subcommand as [Subcommands]. */
    private fun subcommand(name: String, label: String, args: List<String>, depth: Int): Reach? {
        val at = Subcommands.at(name, args)
        val sub = at?.let { args.getOrNull(it) }
        val rest = at?.let { args.drop(it + 1) }.orEmpty()
        return when {
            at == null -> Subcommands.unknownOption(name, label, args)
            // Bare `bundle` installs.
            sub == null && name in BUNDLERS -> Reach("$label install").takeIf { args.none { it in INFO } }
            sub == RUNS[name] -> command(skipOptions(rest, VALUED[name].orEmpty()) ?: return NetworkCommand.UNREADABLE, depth)
            else -> Subcommands.reach(name, label, args)
        }
    }

    /** [args] after the options in [valued] (each with its value) and `--`; null when another option comes first. */
    private fun skipOptions(args: List<String>, valued: Set<String>): List<String>? {
        var i = 0
        while (i < args.size && args[i].startsWith("-") && args[i] != "--") {
            val option = args[i].substringBefore('=')
            i += when {
                option in valued -> if ('=' in args[i]) 1 else 2
                option in FLAGS -> 1
                else -> return null
            }
        }
        return args.drop(if (args.getOrNull(i) == "--") i + 1 else i)
    }

    /** dotenv-cli (`dotenv -e .env -- x`) and python-dotenv (`dotenv run -- x`). */
    private fun dotenv(args: List<String>, depth: Int): Reach? {
        val rest = skipOptions(args, DOTENV_VALUED) ?: return NetworkCommand.UNREADABLE
        val command = if (rest.firstOrNull() == "run") skipOptions(rest.drop(1), DOTENV_VALUED) else rest
        return if (command == null) NetworkCommand.UNREADABLE else command(command, depth)
    }

    /** hyperfine's command lines, and the ones its `--prepare`, `--setup` and `--cleanup` run. */
    private fun hyperfine(args: List<String>, depth: Int): Reach? {
        val lines = mutableListOf<String>()
        var i = 0
        var unknown = false
        while (i < args.size && !unknown) {
            val a = args[i]
            val option = a.substringBefore('=')
            val width = if ('=' in a) 1 else 2
            when {
                !a.startsWith("-") -> lines += a
                option in HYPERFINE_COMMANDS -> lines += (if ('=' in a) a.substringAfter('=') else args.getOrNull(i + 1)).orEmpty()
                else -> unknown = option !in HYPERFINE_VALUED && option !in HYPERFINE_FLAGS
            }
            i += if (a.startsWith("-") && option !in HYPERFINE_FLAGS) width else 1
        }
        return if (unknown || lines.isEmpty()) NetworkCommand.UNREADABLE else NetworkCommand.best(lines.map { NetworkCommand.line(it, depth + 1) })
    }

    /** The command in [argv], read in turn; nothing to run can't be read. */
    private fun command(argv: List<String>, depth: Int): Reach? =
        if (argv.isEmpty()) NetworkCommand.UNREADABLE else NetworkCommand.program(argv, depth + 1)

    private val BUNDLERS = setOf("bundle", "bundler")
    private val INFO = setOf("--version", "-v", "-V", "--help", "-h")

    private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*", RegexOption.DOT_MATCHES_ALL)

    /** The subcommand that runs a command, per program. */
    private val RUNS = mapOf("poetry" to "run", "pipenv" to "run", "pdm" to "run", "hatch" to "run", "conda" to "run", "bundle" to "exec", "bundler" to "exec")

    /** Options of that subcommand that take a value. */
    private val VALUED = mapOf(
        "conda" to setOf("-n", "--name", "-p", "--prefix", "--cwd"),
        "pdm" to setOf("-p", "--project", "-L", "--lockfile"),
        "hatch" to setOf("-e", "--env"),
    )

    /** Flags any of them may take there. */
    private val FLAGS = setOf("--no-capture-output", "--live-stream", "-v", "--verbose", "-q", "--quiet", "--debug", "-o", "--override", "--no-color", "-s", "--site-packages")

    private val DOTENV_VALUED = setOf("-e", "-v", "-f", "--file")

    private val HYPERFINE_COMMANDS = setOf("-p", "--prepare", "-s", "--setup", "-c", "--cleanup", "--conclude")
    private val HYPERFINE_VALUED = setOf(
        "-w", "--warmup", "-r", "--runs", "-m", "--min-runs", "-M", "--max-runs", "-n", "--command-name", "-u", "--time-unit", "--style",
        "--export-json", "--export-csv", "--export-markdown", "--export-asciidoc", "--export-orgmode", "--output", "--sort",
    )
    private val HYPERFINE_FLAGS = setOf("-N", "--shell=none", "-i", "--ignore-failure", "--show-output", "-D", "--debug-mode")
}
