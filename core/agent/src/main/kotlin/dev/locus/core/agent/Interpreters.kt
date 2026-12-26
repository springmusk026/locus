package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase

/**
 * Interpreters for [NetworkCommand]: inline code (`python3 -c`, `node -e`, `perl -ne`) that mentions
 * sockets, HTTP or running another program reaches the network ([InlineMarkers]); a module run with `-m`
 * is read as a command (`python3 -m pip install`; `python3 -m http.server --bind 127.0.0.1` is a local server); and an
 * interpreter with no script and no inline code reads its program from its input: a here-document
 * (`python3 - <<'EOF'`) is read as inline code, anything else (`echo '…' | python3`, `python3 < x.py`)
 * can't be read. A script run from a file isn't read. Versioned names (`python3.12`, `lua5.4`, `php83`)
 * count as their family ([family]).
 */
internal object Interpreters {
    val NAMES = setOf("python", "pypy", "node", "nodejs", "bun", "deno", "perl", "ruby", "php", "lua", "luajit", "tclsh")

    private val VERSIONED = Regex("(python|pypy|pip|lua|luajit|php|ruby|node|nodejs|perl|tclsh)[0-9][0-9.]*")

    /** [name] without a version (`python3.12` → python, `pip3` → pip, `node20` → node). */
    fun family(name: String): String = VERSIONED.matchEntire(name)?.groupValues?.get(1) ?: name

    /**
     * What running [family] (called as [label]) with [args] reaches, or null when it runs a script file.
     * [stdin]: the here-document it reads, when that is its whole input.
     */
    fun reach(family: String, label: String, args: List<String>, depth: Int, stdin: String? = null): NetworkCommand.Reach? {
        val scan = scan(family, args)
        val module = scan.module
        val code = codeParts(family, args).joinToString("") { "$it\n" }
        // Code an option loads before a script (`node --import=data:…`, `perl '-Mstrict;system(…)'`, `ruby -rsocket`) is read too.
        val preamble = if (!scan.inline && code.isNotBlank()) inline(family, label, code) else null
        return preamble ?: when {
            family == "php" && InterpreterModules.prepends(args) -> NetworkCommand.UNREADABLE
            module != null -> InterpreterModules.module(family, label, module, scan.rest, depth)
            scan.inline -> inline(family, label, code)
            scan.stdin -> if (stdin == null) NetworkCommand.UNREADABLE else inline(family, label, stdin)
            else -> null
        }
    }

    /**
     * [code] run by [family] (called as [label]): it reaches the network when it mentions sockets, HTTP or running a
     * program; a variable in it (`python3 -c "$C"`) means the code that runs isn't written down.
     */
    fun inline(family: String, label: String, code: String): NetworkCommand.Reach? = when {
        ShellText.VAR in code || ShellText.MARK in code -> NetworkCommand.UNREADABLE
        InlineMarkers.mentions(family, code) -> NetworkCommand.Reach(ApprovalLineText(ApprovalPhrase.REASON_NETWORK_INLINE, label))
        else -> null
    }


    private class Scan(val stdin: Boolean = false, val inline: Boolean = false, val module: String? = null, val rest: List<String> = emptyList())

    private val SCRIPT = Scan()
    private val STDIN = Scan(stdin = true)
    private val INLINE_CODE = Scan(inline = true)

    /** Reads [args] up to the script, the inline code or the module; an option's value is skipped. */
    private fun scan(family: String, args: List<String>): Scan {
        var i = 0
        var found: Scan? = null
        while (found == null && i < args.size) {
            val a = args[i]
            found = option(family, a, args.subList(i + 1, args.size))
            i += if (a in VALUED[family].orEmpty()) 2 else 1
        }
        return found ?: STDIN
    }

    private fun option(family: String, a: String, after: List<String>): Scan? = when {
        a == "-" || a == "--" && after.isEmpty() -> STDIN
        a == "--" || runsNoInput(family, a) -> SCRIPT
        INLINE[family]?.matches(a) == true -> INLINE_CODE
        family in PYTHONS && a.startsWith("-m") -> module(a, after)
        else -> null
    }

    /** A script's name, php's `-f file`, or an option that prints and exits: nothing is read from the input. */
    private fun runsNoInput(family: String, a: String): Boolean =
        !a.startsWith("-") || family == "php" && (a == "-f" || a == "-F") || a in INFO || a in NO_INPUT[family].orEmpty()

    /** `python3 -m pip …` or `python3 -mpip …`: the module, then the words after it. */
    private fun module(a: String, after: List<String>): Scan {
        val name = if (a == "-m") after.firstOrNull() else a.drop(2)
        return name?.let { Scan(module = it, rest = if (a == "-m") after.drop(1) else after) } ?: STDIN
    }

    private val PYTHONS = setOf("python", "pypy")

    /** Options that print and exit, so nothing is read from the input. */
    private val INFO = setOf("-V", "--version", "-h", "--help")

    /** Per family: options that run nothing from the input (`-v` is a version everywhere but python, where it's verbose). */
    private val NO_INPUT = mapOf(
        // `node --test` and `--run` run test files and package.json scripts from disk.
        "node" to setOf("-v", "--test", "--run"), "nodejs" to setOf("-v", "--test", "--run"), "bun" to setOf("-v"), "perl" to setOf("-v"), "ruby" to setOf("-v"),
        "php" to setOf("-v", "-S", "-i", "-m", "-l"), "lua" to setOf("-v"), "luajit" to setOf("-v"),
    )

    /** Per family: the options that take the next word as their value. */
    private val VALUED: Map<String, Set<String>> = buildMap {
        setOf("-W", "-X", "-Q", "--check-hash-based-pycs").let { put("python", it); put("pypy", it) }
        setOf("-r", "--require", "--import", "--loader", "--experimental-loader", "-C", "--conditions", "--input-type", "--title", "--env-file", "--preload", "--cwd", "--config")
            .let { put("node", it); put("nodejs", it); put("bun", it) }
        put("perl", setOf("-I"))
        put("ruby", setOf("-I", "-r", "-C", "-E", "--encoding"))
        put("php", setOf("-c", "-d", "-z", "-t"))
        setOf("-l", "-j").let { put("lua", it); put("luajit", it) }
        put("tclsh", setOf("-encoding"))
    }

    /** Per family: the option that gives inline code, also in a bundle of switches (`perl -lne`, `ruby -ne`). */
    private val INLINE: Map<String, Regex> = buildMap {
        Regex("-[bBdEhiIOPqRsSuvx]*c.*", RegexOption.DOT_MATCHES_ALL).let { put("python", it); put("pypy", it) }
        Regex("-p?e|-p|--eval(=.*)?|--print(=.*)?", RegexOption.DOT_MATCHES_ALL).let { put("node", it); put("nodejs", it); put("bun", it) }
        put("perl", Regex("-[0-9aClnpsiTtUuWwX]*[eE].*", RegexOption.DOT_MATCHES_ALL))
        put("ruby", Regex("-[0-9adlnpsSvwWy]*e.*", RegexOption.DOT_MATCHES_ALL))
        put("php", Regex("-[rBRE].*", RegexOption.DOT_MATCHES_ALL))
        Regex("-e.*", RegexOption.DOT_MATCHES_ALL).let { put("lua", it); put("luajit", it) }
    }

    /** Per family: inline code in the option's own word (`python3 -cCODE`, `perl -e'CODE'`, `node --eval=CODE`), as group 1. */
    private val ATTACHED: Map<String, Regex> = buildMap {
        Regex("-[bBdEhiIOPqRsSuvx]*c(.+)", RegexOption.DOT_MATCHES_ALL).let { put("python", it); put("pypy", it) }
        Regex("--(?:eval|print)=(.*)", RegexOption.DOT_MATCHES_ALL).let { put("node", it); put("nodejs", it); put("bun", it) }
        put("perl", Regex("-[0-9aClnpsiTtUuWwX]*[eE](.+)", RegexOption.DOT_MATCHES_ALL))
        put("ruby", Regex("-[0-9adlnpsSvwWy]*e(.+)", RegexOption.DOT_MATCHES_ALL))
        put("php", Regex("-[rBRE](.+)", RegexOption.DOT_MATCHES_ALL))
        Regex("-e(.+)", RegexOption.DOT_MATCHES_ALL).let { put("lua", it); put("luajit", it) }
    }

    /**
     * The inline code in [args] and the modules it loads (`perl -MIO::Socket`, `ruby -rsocket`, `node -r`,
     * `lua -l socket`), read from the options before the first plain word; what follows (the code's own
     * arguments, file names) isn't code.
     */
    /**
     * The inline code and loaded modules in [args], one per option that gives one; [UrlArgs] leaves them to
     * [InlineMarkers], which reads a URL in code, and a substitution's text in Perl code as data.
     */
    fun codeParts(family: String, args: List<String>): List<String> {
        val parts = mutableListOf<String>()
        var i = 0
        while (i < args.size && isOption(args[i])) {
            val (value, used) = optionValue(family, args[i], args.getOrNull(i + 1))
            value?.let { parts += it }
            i += used
        }
        return parts
    }

    private fun isOption(a: String) = a.startsWith("-") && a != "-" && a != "--"

    /** The code or module option [a] (followed by [next]) gives, if any, and how many words it takes. */
    private fun optionValue(family: String, a: String, next: String?): Pair<String?, Int> = when {
        INLINE[family]?.matches(a) == true -> attachedCode(family, a)?.let { it to 1 } ?: (next to 2)
        a in LOADS[family].orEmpty() -> next?.let(InterpreterModules::loaded) to 2
        LOADS[family].orEmpty().any { a.startsWith("$it=") } -> InterpreterModules.loaded(a.substringAfter('=')) to 1
        LOAD_PREFIXES[family].orEmpty().any { a.startsWith(it) && a.length > it.length } -> a.drop(2) to 1
        a in VALUED[family].orEmpty() -> null to 2
        else -> null to 1
    }

    /** `--eval=code`, `-ccode`, `-e'code'`: the code in the option's own word. */
    private fun attachedCode(family: String, a: String): String? = ATTACHED[family]?.matchEntire(a)?.groupValues?.get(1)

    private val NODE_LOADS = setOf("-r", "--require", "--import", "--loader", "--experimental-loader")

    /** Per family: options whose next word is a module the code loads. */
    private val LOADS = mapOf(
        "node" to NODE_LOADS, "nodejs" to NODE_LOADS, "bun" to setOf("-r", "--preload"),
        "ruby" to setOf("-r"), "lua" to setOf("-l"), "luajit" to setOf("-l"),
    )

    /** Per family: options with the module in the same word (`-MIO::Socket`, `-rsocket`). */
    private val LOAD_PREFIXES = mapOf("perl" to listOf("-M", "-m"), "ruby" to listOf("-r"), "lua" to listOf("-l"), "luajit" to listOf("-l"))
}
