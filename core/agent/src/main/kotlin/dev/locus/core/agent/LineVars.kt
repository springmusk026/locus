package dev.locus.core.agent

/**
 * Variables a shell line sets, for [NetworkCommand] while it reads that line (and any `sh -c` string in it).
 * They let a `$VAR` be judged by what it can hold where that matters: a socket path (`D=/dev/tcp; … > $D/h/80`,
 * [socket]) and a loopback port ([Loopback]: `PORT=8080; curl localhost:$PORT`, but not `PORT=1@evil.example`).
 *
 * Every `NAME=value` and `NAME+=value` word of the line counts, in any order and wherever it stands, and so
 * do `${NAME:=value}` and the words of `for NAME in …`: the order things run in isn't followed. A line can also set a variable to something it
 * doesn't show: `read`, `mapfile`, `printf -v`, `getopts`, a nameref, a sourced file, or
 * `export $(…)`. Such a name has no known values ([values] is null). One the line doesn't set at all comes from
 * the environment and has none (an empty list).
 */
internal object LineVars {
    private val frames = ThreadLocal.withInitial { ArrayDeque<LineSettings>() }

    /** Runs [block] with what [commands] set known, on top of the lines it is read inside. */
    fun <T> with(commands: List<SimpleCommand>, block: () -> T): T {
        val stack = frames.get()
        stack.addLast(LineSettings(commands))
        return try {
            block()
        } finally {
            stack.removeLast()
        }
    }

    /** Every value [name] is given in the lines being read, enclosing ones included; null when one of them may set it to something else. */
    fun values(name: String): List<String>? {
        val lines = frames.get()
        return if (SHELL_SET.matches(name) || lines.any { it.hides(name) }) null else lines.flatMap { it.assigned[name].orEmpty() }
    }

    /** The names of the variables [word] expands (`$D`, `${D}`, `${D:-x}`). */
    fun names(word: String): List<String> {
        val found = mutableListOf<String>()
        var at = word.indexOf(ShellText.VAR)
        while (at >= 0) {
            val start = at + 2 + if (word.getOrNull(at + 2) == '{') 1 else 0
            var end = start
            while (end < word.length && (word[end].isLetterOrDigit() || word[end] == '_')) end++
            if (end > start) found += word.substring(start, end)
            at = word.indexOf(ShellText.VAR, end)
        }
        return found
    }

    /**
     * The socket path [word] reaches through a variable: one with a `/dev/tcp`-like value in this line (or one put
     * together with `+=`), or a word that goes on to `/tcp/`, `/udp/` or `/inet` after a variable (`$X/tcp/h/80`).
     * Null when there is none.
     */
    fun socket(word: String): NetworkCommand.Reach? {
        val at = word.indexOf(ShellText.VAR)
        if (at < 0) return null
        val after = ShellText.plain(word.substring(at))
        val path = SOCKETS.firstOrNull { (_, marker) -> marker in after }?.first
            ?: names(word).firstNotNullOfOrNull { n -> frames.get().firstNotNullOfOrNull { it.sockets[n] } }
        return path?.let { NetworkCommand.Reach(it) }
    }

    /** The socket path in [value], if any. */
    fun socketIn(value: String): String? = SOCKETS.firstOrNull { (p, _) -> p in value }?.first

    /** Socket paths, and what a word holds after a variable when it names one. */
    private val SOCKETS = listOf("/dev/tcp" to "/tcp/", "/dev/udp" to "/udp/", "/inet" to "/inet")

    /** Variables the shell sets by itself (`$_` is the last word of the command before). */
    private val SHELL_SET = Regex("_|REPLY|MAPFILE|OPTARG|PWD|OLDPWD|DIRSTACK|COPROC|BASH_.*")
}

/** What the commands of one line set, for [LineVars]. */
private class LineSettings(commands: List<SimpleCommand>) {
    /** The values each name is given, as written. */
    val assigned: Map<String, List<String>>

    /** The names whose values, one by one or joined, hold a socket path, and that path. */
    val sockets: Map<String, String>

    /** Words that are a name and nothing else, outside `export PORT` and the like: `read PORT`, `for PORT` with no list. */
    private val bare = mutableSetOf<String>()

    /** Options of the builtins that take a variable's name, which may be attached (`printf -vPORT`). */
    private val options = mutableListOf<String>()

    /** Something in the line may set any variable. */
    private var anything = false

    init {
        val found = mutableMapOf<String, MutableList<String>>()
        fun assign(name: String, value: String) { found.getOrPut(name) { mutableListOf() } += ShellText.plain(value) }
        commands.forEach { c ->
            (c.words + c.redirects).forEach { w ->
                ASSIGNMENT.matchEntire(w)?.let { assign(it.groupValues[1], it.groupValues[2]) }
                if ("\${" in w) DEFAULTED.findAll(w).forEach { assign(it.groupValues[1], it.groupValues[2]) }
            }
            val words = c.words.dropWhile { it in LEADING || ASSIGNMENT.matches(it) }
            // `for PORT in 3000 3001`: each word is a value.
            if (words.firstOrNull() in LOOPS && words.getOrNull(2) == "in") {
                if (unwritten(words[1])) anything = true else words.drop(LOOP_WORDS).flatMap(::numbers).forEach { assign(words[1], it) }
            } else {
                setters(words)
            }
        }
        assigned = found
        sockets = buildMap {
            found.forEach { (name, values) -> (values.firstNotNullOfOrNull(LineVars::socketIn) ?: LineVars.socketIn(values.joinToString("")))?.let { put(name, it) } }
        }
    }

    /** The numbers that braces in a `for` list stand for (`{3000,3001}`, or `{3000..3003}` by its two ends); any other [word] as it is. */
    private fun numbers(word: String): List<String> {
        val range = NUMBER_RANGE.matchEntire(word)?.groupValues
        return when {
            range != null -> listOf(range[1], range[2])
            NUMBER_LIST.matches(word) -> word.trim('{', '}').split(',')
            else -> listOf(word)
        }
    }

    /** Whether this line may give [name] a value it doesn't show. */
    fun hides(name: String): Boolean = anything || name in bare || options.any { it.endsWith(name) }

    /** Notes what the command [words] (its program first) sets in another way than an assignment. */
    private fun setters(words: List<String>) {
        val program = words.firstOrNull() ?: return
        val args = words.drop(1)
        when (program) {
            "source", "." -> anything = true
            // `export PORT` keeps the value; `declare -n ref=PORT` makes another name for it.
            in DECLARE -> anything = anything || args.any(::unwritten) || args.any { it.startsWith("-") && 'n' in it }
            in NAMING -> if (program != "printf" || args.firstOrNull()?.startsWith("-") == true) {
                options += args.filter { it.startsWith("-") }
                anything = anything || args.any(::unwritten)
            }
        }
        if (program !in DECLARE) bare += words.filter(NAME::matches)
    }

    /** The name [word] sets isn't written down: a variable, a substitution or braces stand in it. */
    private fun unwritten(word: String) = word.substringBefore('=').any { it == '$' || it == '{' }

    private companion object {
        /** `NAME=value`, `NAME+=value`, `NAME[0]=value`. */
        val ASSIGNMENT = Regex("([A-Za-z_][A-Za-z0-9_]*)(?:\\[[^\\]]*\\])?\\+?=(.*)", RegexOption.DOT_MATCHES_ALL)

        /** `${NAME:=value}` and `${NAME=value}`. */
        val DEFAULTED = Regex("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?:\\[[^\\]}]*\\])?:?=([^}]*)")
        val NUMBER_RANGE = Regex("\\{([0-9]+)\\.\\.([0-9]+)(?:\\.\\.-?[0-9]+)?\\}")
        val NUMBER_LIST = Regex("\\{[0-9]+(?:,[0-9]+)+\\}")
        val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        /** Words before the builtin that runs. */
        val LEADING = setOf("!", "{", "then", "else", "elif", "do", "if", "while", "until", "time", "command", "builtin")

        val LOOPS = setOf("for", "select")

        /** `for NAME in`. */
        const val LOOP_WORDS = 3

        /** They set or keep the variables they name; the values are written as assignments. */
        val DECLARE = setOf("export", "declare", "typeset", "local", "readonly", "unset")

        /** Builtins that put what they read or make into the variables they name. */
        val NAMING = setOf("read", "mapfile", "readarray", "printf", "getopts", "wait")
    }
}
