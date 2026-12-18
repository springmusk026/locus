package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase

/**
 * Interpreters for [NetworkCommand]: inline code (`python3 -c`, `node -e`, `perl -ne`) that mentions
 * sockets, HTTP or running another program reaches the network; a module run with `-m` is read as a
 * command (`python3 -m pip install`); and an interpreter with no script and no inline code reads its
 * program from its input (`echo '…' | python3`), which Locus can't read. A script run from a file isn't
 * read. Versioned names (`python3.12`, `lua5.4`, `php83`) count as their family ([family]).
 */
internal object Interpreters {
    val NAMES = setOf("python", "pypy", "node", "nodejs", "bun", "deno", "perl", "ruby", "php", "lua", "luajit", "tclsh")

    private val VERSIONED = Regex("(python|pypy|pip|lua|luajit|php|ruby|node|nodejs|perl|tclsh)[0-9][0-9.]*")

    /** [name] without a version (`python3.12` → python, `pip3` → pip, `node20` → node). */
    fun family(name: String): String = VERSIONED.matchEntire(name)?.groupValues?.get(1) ?: name

    /** What running [family] (called as [label]) with [args] reaches, or null when it runs a script file. */
    fun reach(family: String, label: String, args: List<String>, depth: Int): NetworkCommand.Reach? {
        val scan = scan(family, args)
        val module = scan.module
        return when {
            module != null -> if (mentionsNetwork(module)) NetworkCommand.Reach("$label -m $module") else NetworkCommand.program(listOf(module) + scan.rest, depth)
            scan.inline -> NetworkCommand.Reach(ApprovalLineText(ApprovalPhrase.REASON_NETWORK_INLINE, label)).takeIf { mentionsNetwork(args.joinToString(" ")) }
            scan.stdin -> NetworkCommand.UNREADABLE
            else -> null
        }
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
            found = option(family, a, args.drop(i + 1))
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
        "node" to setOf("-v"), "nodejs" to setOf("-v"), "bun" to setOf("-v"), "perl" to setOf("-v"), "ruby" to setOf("-v"),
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
        Regex("-[bBdEhiIOPqRsSuvx]*c").let { put("python", it); put("pypy", it) }
        Regex("-p?e|-p|--eval(=.*)?|--print(=.*)?", RegexOption.DOT_MATCHES_ALL).let { put("node", it); put("nodejs", it); put("bun", it) }
        put("perl", Regex("-[0-9aClnpsiTtUuWwX]*[eE]"))
        put("ruby", Regex("-[0-9adlnpsSvwWy]*e"))
        put("php", Regex("-[rBRE]"))
        Regex("-e.*", RegexOption.DOT_MATCHES_ALL).let { put("lua", it); put("luajit", it) }
    }

    private fun mentionsNetwork(code: String): Boolean = code.lowercase().let { c -> NETWORK_MARKERS.any { it in c } }

    /** Words in inline code that open a connection, name an address, or run another program (which could). */
    private val NETWORK_MARKERS = listOf(
        "socket", "http", "urllib", "urlopen", "requests", "fetch(", "net.", "net::", "net/", "'net'", "\"net\"", "node:net", "dgram",
        "xmlhttprequest", "lwp", "fsockopen", "curl", "smtp", "ftp", "://", "/dev/tcp", "/dev/udp",
        "subprocess", "system(", "popen", "child_process", "exec(", "execsync", "spawn", "eval(", "`",
    )
}
