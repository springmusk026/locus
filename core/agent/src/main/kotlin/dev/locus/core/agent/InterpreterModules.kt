package dev.locus.core.agent

/** For [Interpreters]: modules run with `python3 -m`, and code an option loads before a script. */
internal object InterpreterModules {
    /**
     * `python3 -m mod …`: a local server (`http.server`) is local; `timeit` runs its arguments as code; `code` and
     * `pdb` read code or commands from their input; `cProfile`, `profile` and `trace` run a script or, with `-m`,
     * another module; any other module is read as a command (`python3 -m pip install` is `pip install`).
     */
    fun module(family: String, label: String, module: String, rest: List<String>, depth: Int): NetworkCommand.Reach? {
        val inner = rest.indexOf("-m")
        return when {
            module in LOCAL_MODULES -> null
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

    /** Modules that serve the workspace from this phone rather than reach out (`python3 -m http.server 8000`). */
    private val LOCAL_MODULES = setOf("http.server")
}
