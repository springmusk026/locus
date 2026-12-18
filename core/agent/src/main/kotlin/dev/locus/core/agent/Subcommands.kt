package dev.locus.core.agent

/**
 * Subcommands that fetch or publish, for [NetworkCommand] and [PackageRunners]: the ones in
 * [CommandSafety.FETCHING_SUBCOMMANDS] and [MORE]. A program's own options before the subcommand
 * (`npm --prefix app test`, `pip --proxy p install`, `docker --context x pull`) are skipped with their
 * values when Locus knows them; with one it doesn't know, the next word may be its value, so which
 * subcommand runs can't be told: when a later word is a fetching subcommand it counts as reaching the
 * network ([unknownOption]), otherwise as one Locus can't read.
 */
internal object Subcommands {
    /** The subcommand of [name] (called as [label]) in [args] that fetches or publishes, if it runs one. */
    fun reach(name: String, label: String, args: List<String>): NetworkCommand.Reach? {
        val fetching = fetching(name)
        val at = if (fetching.isEmpty() && name !in TWO_LEVEL) args.size else at(name, args)
        val sub = at?.let { args.getOrNull(it) }
        val nested = sub?.let { nested(name, it, args.drop(at + 1)) }
        return when {
            at == null -> unknownOption(name, label, args)
            nested != null -> NetworkCommand.Reach("$label $sub $nested")
            sub != null && sub in fetching -> NetworkCommand.Reach("$label $sub")
            else -> null
        }
    }

    /**
     * A second-level subcommand that fetches, after [sub] of [name]: `flutter pub get`, `dart pub publish`,
     * `yarn global add`, `pnpm env use`, `git lfs pull`; and `go run pkg@version`, which downloads the package.
     */
    fun nested(name: String, sub: String, rest: List<String>): String? {
        val next = rest.firstOrNull { !it.startsWith("-") }
        return when {
            name == "go" && sub == "run" -> next?.takeIf { '@' in it }
            else -> next?.takeIf { it in NESTED[name to sub].orEmpty() }
        }
    }

    /** Programs whose fetching subcommands are only second-level ones ([nested]). */
    private val TWO_LEVEL = setOf("flutter", "dart")

    private val NESTED = mapOf(
        ("flutter" to "pub") to setOf("get", "upgrade", "add", "downgrade", "outdated", "cache", "global", "publish"),
        ("dart" to "pub") to setOf("get", "upgrade", "add", "downgrade", "outdated", "cache", "global", "publish"),
        ("yarn" to "global") to setOf("add", "upgrade", "upgrade-interactive"),
        ("pnpm" to "env") to setOf("use", "add"),
        ("git" to "lfs") to setOf("pull", "push", "fetch", "clone", "pointer"),
    )

    /**
     * [name]'s subcommand can't be told after an option Locus doesn't know: if any plain word after it is one
     * that fetches or publishes (`npm --legacy-peer-deps install x`), that reaches the network; else it can't be read.
     */
    fun unknownOption(name: String, label: String, args: List<String>): NetworkCommand.Reach =
        args.firstOrNull { !it.startsWith("-") && it in fetching(name) && it !in RUNS[name].orEmpty() }?.let { NetworkCommand.Reach("$label $it") } ?: NetworkCommand.UNREADABLE

    /**
     * Whether the word where [name]'s subcommand goes holds a variable or `$'…'` (`git "$x" origin`,
     * `pip $'install' x`), so which subcommand runs isn't written down: for git and every program with
     * subcommands Locus reads.
     */
    fun variable(name: String, args: List<String>): Boolean {
        val reads = name == "git" || fetching(name).isNotEmpty() || name in PackageRunners.NAMES || name in ScriptRunners.NAMES
        val at = if (!reads) null else if (name == "git") GitCommand.subcommandIndex(args) else at(name, args)
        return at != null && args.getOrNull(at)?.let { ShellText.VAR in it || ShellText.MARK in it } == true
    }

    /** The subcommands of [name] that fetch or publish. */
    fun fetching(name: String): Set<String> = CommandSafety.FETCHING_SUBCOMMANDS[name].orEmpty() + MORE[name].orEmpty()

    /**
     * Where [name]'s subcommand is in [args] after its own options (`args.size` when there is none), or null
     * when an option before it isn't one Locus knows for [name].
     */
    fun at(name: String, args: List<String>): Int? {
        val valued = VALUED[name].orEmpty()
        val flags = FLAGS[name].orEmpty() + COMMON_FLAGS
        // `cargo +nightly install`: a toolchain first, not the subcommand.
        var i = if (name in TOOLCHAINS && args.firstOrNull()?.startsWith("+") == true) 1 else 0
        var at: Int? = UNDECIDED
        while (at == UNDECIDED) {
            val a = args.getOrNull(i)
            val option = a?.substringBefore('=')
            at = when {
                a == null || !a.startsWith("-") -> i
                a == "--" -> i + 1
                option in valued -> UNDECIDED.also { i += if ('=' in a) 1 else 2 }
                option in flags -> UNDECIDED.also { i++ }
                else -> null
            }
        }
        return at
    }

    private const val UNDECIDED = -1

    private val TOOLCHAINS = setOf("cargo", "rustup", "rustc")

    /** Subcommands that run an installed binary, read by [PackageRunners] (`npm x jest`), so not a sign of fetching on their own. */
    private val RUNS = mapOf("npm" to setOf("exec", "x"), "bun" to setOf("x"), "uv" to setOf("run"))

    /** Fetching or publishing subcommands beyond [CommandSafety.FETCHING_SUBCOMMANDS] (which [CommandSafety.mayFetch] reads). */
    private val MORE = mapOf(
        "npm" to setOf(
            "publish", "unpublish", "login", "adduser", "ping", "dist-tag", "deprecate", "owner", "access", "token", "up", "udpate", "it", "install-test",
            "install-ci-test", "clean-install", "cit", "isntall", "in", "ins", "inst", "insta", "instal", "isnt", "isnta", "isntal", "sit", "ic",
        ),
        "pnpm" to setOf("publish", "login", "fetch"),
        "yarn" to setOf("publish", "login"),
        "bun" to setOf("publish", "upgrade", "outdated"),
        "uv" to setOf("publish"),
        "poetry" to setOf("publish"),
        "pip" to setOf("wheel"),
        "pip3" to setOf("wheel"),
        "pipenv" to setOf("install", "sync", "update", "lock", "upgrade"),
        "pdm" to setOf("add", "install", "sync", "update", "lock", "publish", "self"),
        "hatch" to setOf("publish"),
        "twine" to setOf("upload", "register"),
        "gem" to setOf("push", "owner", "yank", "signin"),
        "flutter" to setOf("upgrade", "precache", "create", "downgrade"),
        "cargo" to setOf("publish", "login", "yank", "owner"),
        "apk" to setOf("add", "update", "upgrade", "fetch"),
        "apt" to setOf("install", "update", "upgrade", "dist-upgrade", "full-upgrade", "download", "source", "build-dep"),
        "apt-get" to setOf("install", "update", "upgrade", "dist-upgrade", "download", "source", "build-dep"),
        "conda" to setOf("install", "create", "update"),
        "hg" to setOf("clone", "pull", "push"),
        "svn" to setOf("checkout", "co", "update", "up", "commit", "ci"),
    )

    /** Flags any of them may take before the subcommand. */
    private val COMMON_FLAGS = setOf("-q", "--quiet", "-v", "--verbose", "-s", "--silent", "--no-color", "--json", "--version", "-V", "--help", "-h")

    /** Per program: options before the subcommand that take a value, in the next word or after `=`. */
    private val VALUED: Map<String, Set<String>> = buildMap {
        put("npm", setOf("--prefix", "-C", "-w", "--workspace", "--loglevel", "--registry", "--cache", "--tag", "--scope", "--include", "--omit", "--otp"))
        put("pnpm", setOf("--filter", "-F", "-C", "--dir", "--reporter", "--loglevel", "--workspace-concurrency", "--test-pattern", "--resume-from"))
        put("yarn", setOf("--cwd"))
        put("bun", setOf("--cwd"))
        setOf("--proxy", "--cert", "--client-cert", "--log", "--cache-dir", "--timeout", "--retries", "--exists-action").let { put("pip", it); put("pip3", it) }
        put("uv", setOf("--directory", "--project", "--cache-dir", "--color"))
        put("go", setOf("-C"))
        put("cargo", setOf("-C", "--color", "-Z"))
        put("docker", setOf("--context", "-c", "-H", "--host", "--config", "-l", "--log-level"))
        put("poetry", setOf("-C", "--directory", "-P", "--project"))
        setOf("-o", "--option", "-c", "--config-file", "-t", "--target-release").let { put("apt", it); put("apt-get", it) }
        put("apk", setOf("-X", "--repository", "-p", "--root", "--arch", "--keys-dir", "--cache-dir", "--repositories-file"))
        put("hg", setOf("-R", "--repository", "--cwd"))
        put("svn", setOf("--username", "--password", "--config-dir"))
        put("composer", setOf("-d", "--working-dir"))
    }

    /** Per program: options before the subcommand without a value. */
    private val FLAGS: Map<String, Set<String>> = buildMap {
        put(
            "npm",
            setOf(
                "-d", "-ws", "--workspaces", "--if-present", "-g", "--global", "-y", "--yes", "--offline", "--prefer-offline", "--prefer-online",
                "--ignore-scripts", "--include-workspace-root", "-p", "--parseable", "--no-audit", "--no-fund", "--foreground-scripts",
            ),
        )
        put(
            "pnpm",
            setOf(
                "-r", "--recursive", "-w", "--workspace-root", "--parallel", "--stream", "--if-present", "--no-bail", "--aggregate-output",
                "--sequential", "--offline", "--prefer-offline", "--fail-if-no-match", "--reverse", "--frozen-lockfile", "-g", "--global",
            ),
        )
        put("yarn", setOf("--verbose", "--offline", "--frozen-lockfile", "--immutable", "--no-progress", "-T", "--top-level"))
        put("bun", setOf("--bun", "--watch", "--hot", "--smol", "--no-install"))
        put("uv", setOf("--offline", "--no-cache", "-n", "--no-progress", "--native-tls", "--no-config"))
        setOf("--isolated", "--no-cache-dir", "--disable-pip-version-check", "--no-input", "--no-color").let { put("pip", it); put("pip3", it) }
        put("docker", setOf("-D", "--debug", "--tls", "--tlsverify"))
        put("cargo", setOf("--frozen", "--locked", "--offline"))
        setOf(
            "-y", "--yes", "--assume-yes", "-qq", "--no-install-recommends", "--no-install-suggests", "-f", "--fix-broken", "-m", "--fix-missing",
            "-d", "--download-only", "--reinstall", "--only-upgrade", "--allow-downgrades",
        ).let { put("apt", it); put("apt-get", it) }
        put("apk", setOf("--no-cache", "-U", "--update-cache", "--no-progress", "--allow-untrusted", "-i", "--interactive"))
        put("svn", setOf("--non-interactive", "--trust-server-cert"))
        put("composer", setOf("-n", "--no-interaction", "--no-ansi", "--ansi"))
    }
}
