package dev.locus.core.agent

import dev.locus.core.agent.NetworkCommand.Reach

/**
 * Package managers and runners, for [NetworkCommand]: running a project's scripts, tests and installed
 * binaries is local (`npm test`, `npm --prefix app run build`, `yarn jest`, `pnpm exec vitest`, `npx tsc`,
 * `bunx eslint`, `uv run pytest`, `deno test`, `deno run main.ts`), and the program they run is read in
 * turn (`npx curl …` runs curl). Installing, adding, updating, publishing and running a package fetched
 * for the occasion reach the network ([Subcommands.fetching]; `npx -y x`, `npx -p x`, `npx x@1`,
 * `npx create-x`, `npx user/repo`, a URL, `uv run --with x`, `deno run https://…`, `deno install`).
 * An option Locus doesn't know before the subcommand or the program makes the command one it can't read.
 * A build or test that downloads on its own isn't seen.
 */
internal object PackageRunners {
    val NAMES = setOf("npx", "pnpx", "bunx", "npm", "pnpm", "yarn", "bun", "uv", "deno")

    fun reach(name: String, label: String, args: List<String>, depth: Int): Reach? = when (name) {
        // pnpx is `pnpm dlx`: it always fetches.
        "pnpx" -> Reach(label)
        "npx", "bunx" -> exec(label, args, depth)
        "uv" -> uv(label, args, depth)
        "deno" -> deno(label, args)
        else -> manager(name, label, args, depth)
    }

    /** npm, pnpm, yarn and bun: the subcommand after their own options ([Subcommands.at]). */
    private fun manager(name: String, label: String, args: List<String>, depth: Int): Reach? {
        val at = Subcommands.at(name, args)
        val sub = at?.let { args.getOrNull(it) }
        val rest = at?.let { args.drop(it + 1) }.orEmpty()
        val nested = sub?.let { Subcommands.nested(name, it, rest) }
        return when {
            at == null -> Subcommands.unknownOption(name, label, args)
            // Bare `yarn` (with only options) installs; npm, pnpm and bun alone print their help.
            sub == null -> Reach("$label install").takeIf { name == "yarn" && args.none { it in INFO } }
            sub in NPX_LIKE[name].orEmpty() -> exec("$label $sub", rest, depth)
            nested != null -> Reach("$label $sub $nested")
            sub in Subcommands.fetching(name) -> Reach("$label $sub")
            else -> script(name, label, sub, rest, depth)
        }
    }

    /** A subcommand [sub] of [name] that doesn't fetch: a script, an installed binary, or one of its own commands. */
    private fun script(name: String, label: String, sub: String, rest: List<String>, depth: Int): Reach? = when {
        // `yarn workspace web test` runs `yarn test` there; `yarn workspaces foreach` runs a command Locus doesn't read.
        name == "yarn" && sub == "workspace" -> manager(name, label, rest.drop(1), depth)
        name == "yarn" && sub == "workspaces" -> NetworkCommand.UNREADABLE
        sub == "exec" || sub == "run" && name in BIN_RUNNERS -> binary(rest, depth)
        sub in SCRIPTS || name == "npm" -> null
        // pnpm, yarn and bun run a script or an installed binary by its name.
        else -> binary(listOf(sub) + rest, depth)
    }

    /** The value of npx's `-c` or `--call`, if it has one. */
    private fun call(args: List<String>): String? {
        val at = args.indexOfFirst { it == "-c" || it == "--call" || it.startsWith("--call=") }
        val a = args.getOrNull(at)
        return if (a != null && '=' in a) a.substringAfter('=') else a?.let { args.getOrNull(at + 1).orEmpty() }
    }

    /** The binary [args] runs, read in turn; an option before it can't be read. */
    private fun binary(args: List<String>, depth: Int): Reach? {
        val rest = if (args.firstOrNull() == "--") args.drop(1) else args
        return if (rest.firstOrNull()?.startsWith("-") == true) NetworkCommand.UNREADABLE else NetworkCommand.program(rest, depth + 1)
    }

    /** npx, pnpx, bunx, `npm exec`, `bun x`: a package spec that names something to fetch reaches the network; a binary's name runs it. */
    private fun exec(label: String, args: List<String>, depth: Int): Reach? {
        val at = start(args, EXEC)
        val spec = args.getOrNull(at).orEmpty()
        val call = call(args)
        return when {
            // `npx -c 'cmd'`, `npm exec --call='cmd'`: a command line, read in turn.
            call != null -> NetworkCommand.line(call, depth + 1)
            at == INFO_ONLY -> null
            at == FETCHES -> Reach(label)
            at < 0 -> NetworkCommand.UNREADABLE
            "://" in spec -> NetworkCommand.URL
            PACKAGE_SPEC.matches(spec) -> Reach(label)
            else -> NetworkCommand.program(args.drop(at), depth + 1)
        }
    }

    private fun uv(label: String, args: List<String>, depth: Int): Reach? {
        val at = Subcommands.at("uv", args)
        val sub = at?.let { args.getOrNull(it) }
        return when {
            at == null -> Subcommands.unknownOption("uv", label, args)
            sub == null -> null
            sub == "run" -> uvRun("$label run", args.drop(at + 1), depth)
            sub in Subcommands.fetching("uv") -> Reach("$label $sub")
            else -> null
        }
    }

    /** `uv run [options] command …`: the command is read in turn; `--with` fetches; `-m mod` runs python's module. */
    private fun uvRun(label: String, args: List<String>, depth: Int): Reach? {
        val at = start(args, UV_RUN)
        val command = args.getOrNull(at).orEmpty()
        return when {
            at == FETCHES -> Reach(label)
            at < 0 -> NetworkCommand.UNREADABLE
            "://" in command -> NetworkCommand.URL
            command == "-m" || command == "--module" -> NetworkCommand.program(listOf("python", "-m") + args.drop(at + 1), depth + 1)
            else -> NetworkCommand.program(args.drop(at), depth + 1)
        }
    }

    private fun deno(label: String, args: List<String>): Reach? {
        val at = start(args, DENO)
        val sub = args.getOrNull(at).orEmpty()
        val rest = args.drop((at + 1).coerceAtLeast(0))
        val code = rest.firstOrNull { !it.startsWith("-") }
        return when {
            at == INFO_ONLY -> null
            at < 0 -> NetworkCommand.UNREADABLE
            sub == "run" || sub == "serve" -> denoRun("$label $sub", rest)
            sub == "eval" -> if (code == null) NetworkCommand.UNREADABLE else Interpreters.inline("deno", label, code)
            sub in DENO_LOCAL && rest.none { "://" in it || REMOTE_SPEC.matches(it) } -> null
            else -> Reach("$label $sub")
        }
    }

    /** `deno run [options] script`: a local script is local; a URL or an `npm:` or `jsr:` package is fetched. */
    private fun denoRun(label: String, args: List<String>): Reach? {
        val at = start(args, DENO_RUN)
        val script = args.getOrNull(at).orEmpty()
        return when {
            at < 0 || script == "-" -> NetworkCommand.UNREADABLE
            "://" in script -> NetworkCommand.URL
            REMOTE_SPEC.matches(script) || args.take(at).any { "://" in it } -> Reach(label)
            else -> null
        }
    }

    /**
     * Where the first plain word is in [args] after the options [runner] knows; or [FETCHES], [INFO_ONLY],
     * or another negative number when there is none or an option isn't known. A [Runner.module] option stops
     * the reading at itself.
     */
    private fun start(args: List<String>, runner: Runner): Int {
        var i = 0
        var at = UNDECIDED
        while (at == UNDECIDED) {
            val a = args.getOrNull(i)
            val option = a?.substringBefore('=')
            at = when {
                a == null || runner.stops(a) -> i
                a == "--" -> i + 1
                a in runner.info -> INFO_ONLY
                option in runner.fetch -> FETCHES
                option in runner.valued -> UNDECIDED.also { i += Runner.width(a) }
                runner.flag(a) -> UNDECIDED.also { i++ }
                else -> UNKNOWN
            }
        }
        return if (at >= args.size) MISSING else at
    }

    /** A runner's options before what it runs. */
    private class Runner(
        val valued: Set<String> = emptySet(),
        val flags: Set<String> = emptySet(),
        val fetch: Set<String> = emptySet(),
        val info: Set<String> = emptySet(),
        val module: Set<String> = emptySet(),
        val prefixes: List<String> = emptyList(),
    ) {
        fun flag(a: String): Boolean = a.substringBefore('=') in flags || prefixes.any { a.startsWith(it) }

        /** A plain word, or a [module] option: what runs starts here. */
        fun stops(a: String): Boolean = !a.startsWith("-") || a.substringBefore('=') in module

        companion object {
            /** How many words a valued option takes: one with `=`, else two. */
            fun width(a: String): Int = if ('=' in a) 1 else 2
        }
    }

    private const val UNDECIDED = -1
    private const val MISSING = -2
    private const val INFO_ONLY = -3
    private const val FETCHES = -4
    private const val UNKNOWN = -5

    private val INFO = setOf("--version", "-v", "-V", "--help", "-h")

    private val EXEC = Runner(
        valued = setOf("-w", "--workspace", "--prefix"),
        flags = setOf("--no", "--no-install", "-q", "--quiet", "--silent", "--bun", "--ws", "--workspaces", "--include-workspace-root", "--ignore-existing"),
        fetch = setOf("-p", "--package", "-y", "--yes"),
        info = INFO,
    )

    private val UV_RUN = Runner(
        valued = setOf("--python", "-p", "--directory", "--project", "--package", "--extra", "--group", "--no-group", "--only-group", "--color", "--cache-dir"),
        flags = setOf(
            "--frozen", "--locked", "--no-sync", "--isolated", "--all-extras", "--no-dev", "--dev", "--active", "--no-project", "--offline", "--exact",
            "--all-packages", "--no-cache", "--no-editable", "--no-default-groups", "--all-groups", "--only-dev", "--no-env-file", "-q", "--quiet",
            "-v", "--verbose", "--script", "-s",
        ),
        fetch = setOf("--with", "--with-editable", "--with-requirements"),
        module = setOf("-m", "--module"),
    )

    private val DENO = Runner(valued = setOf("--log-level", "-L"), flags = setOf("-q", "--quiet"), info = INFO, prefixes = listOf("--unstable"))

    private val DENO_RUN = Runner(
        valued = setOf("-c", "--config", "--import-map", "--lock", "--cert", "--location", "--seed", "--ext", "--env-file", "--inspect-port"),
        flags = setOf("-A", "-R", "-W", "-N", "-E", "-S", "-q", "--quiet", "--watch", "--no-check", "--check", "--no-prompt", "--cached-only", "--no-lock", "--no-config", "--no-remote", "--no-npm"),
        prefixes = listOf("--allow-", "--deny-", "--unstable", "--watch=", "--check="),
    )

    /** deno subcommands that work on local files (unless given a URL or a remote package). */
    private val DENO_LOCAL = setOf("test", "fmt", "lint", "check", "task", "bench", "doc", "coverage", "types", "completions", "info", "init", "lsp", "clean", "help")

    /** `npm:`, `jsr:` and URL module specs, which deno fetches. */
    private val REMOTE_SPEC = Regex("(npm|jsr|https?):.*", RegexOption.DOT_MATCHES_ALL)

    /**
     * A package spec npx fetches rather than a binary's name: a scoped name (`@s/x`), a version (`x@1`), a protocol or host
     * (`github:u/r`, `git+ssh:…`), a starter (`create-x`), a GitHub shorthand (`user/repo`), or a tarball.
     */
    private val PACKAGE_SPEC = Regex("@.*|.+@.*|.*:.*|(.*/)?create-.*|[^@./~][^/]*/.*|.*\\.(tgz|tar\\.gz)", RegexOption.DOT_MATCHES_ALL)

    /** Subcommands that run a binary like npx does. */
    private val NPX_LIKE = mapOf("npm" to setOf("exec", "x"), "bun" to setOf("x"))

    /** Managers whose `run` also runs an installed binary, not just a script. */
    private val BIN_RUNNERS = setOf("yarn", "bun")

    /** Subcommands that run one of the project's own scripts. */
    private val SCRIPTS = setOf("run", "run-script", "rum", "urn", "test", "t", "tst", "start", "stop", "restart")
}
