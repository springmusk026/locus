package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase

/** For [Interpreters]: modules run with `python3 -m`, and code an option loads before a script. */
internal object InterpreterModules {
    /**
     * `python3 -m mod …`: `http.server` is local when it listens on this phone only ([servesPhoneOnly]); `timeit` runs its arguments as code; `code` and
     * `pdb` read code or commands from their input; `cProfile`, `profile` and `trace` run a script or, with `-m`,
     * another module; any other module is read as a command (`python3 -m pip install` is `pip install`).
     */
    fun module(family: String, label: String, module: String, rest: List<String>, depth: Int): NetworkCommand.Reach? {
        val inner = rest.indexOf("-m")
        return when {
            module == HTTP_SERVER -> SERVER.takeUnless { servesPhoneOnly(rest) }
            module == "timeit" -> Interpreters.inline(family, label, rest.joinToString("\n"))
            module in INTERACTIVE_MODULES -> NetworkCommand.UNREADABLE
            module in PROFILERS -> if (inner < 0) null else NetworkCommand.program(listOf(label) + rest.drop(inner), depth + 1)
            InlineMarkers.mentions(family, module) -> NetworkCommand.Reach("$label -m $module")
            else -> NetworkCommand.program(listOf(module) + rest, depth + 1)
        }
    }

    /** php's `-d auto_prepend_file=…` or `auto_append_file`: a file of code run with every script, which isn't read. */
    fun prepends(args: List<String>): Boolean = args.withIndex().any { (i, a) ->
        val setting = if (a == "-d") args.getOrNull(i + 1).orEmpty() else a.removePrefix("-d").takeIf { a.startsWith("-d") }.orEmpty()
        setting.startsWith("auto_prepend_file") || setting.startsWith("auto_append_file")
    }

    private val INTERACTIVE_MODULES = setOf("code", "pdb")
    private val PROFILERS = setOf("cProfile", "profile", "trace")

    /** A module an option loads: a `data:` URL is code (after its `,`, `%xx` escapes decoded); a name or path is read as it is. */
    fun loaded(value: String): String =
        if (value.startsWith("data:")) PERCENT.replace(value.substringAfter(',')) { it.value.drop(1).toInt(HEX).toChar().toString() } else value

    private val PERCENT = Regex("%[0-9A-Fa-f]{2}")
    private const val HEX = 16

    /**
     * Whether `http.server` run with [args] is told to listen on loopback: by default it listens on every network the
     * phone is on. Each `--bind` (`-b`, attached or not, or shortened as Python allows) must name loopback, and a
     * variable is read only where it is a port.
     */
    private fun servesPhoneOnly(args: List<String>): Boolean {
        val binds = args.mapIndexedNotNull { i, a ->
            when {
                BIND.matches(a) -> args.getOrNull(i + 1).orEmpty()
                BIND.matches(a.substringBefore('=')) -> a.substringAfter('=')
                a.startsWith("-b") -> a.drop(2)
                else -> null
            }
        }
        return binds.isNotEmpty() && binds.all(Loopback::bind) && args.all { '$' !in it || Loopback.port(it) }
    }

    private const val HTTP_SERVER = "http.server"
    private val BIND = Regex("-b|--b(?:i(?:nd?)?)?")
    private val SERVER = NetworkCommand.Reach(ApprovalLineText(ApprovalPhrase.REASON_NETWORK_SERVER))
}
