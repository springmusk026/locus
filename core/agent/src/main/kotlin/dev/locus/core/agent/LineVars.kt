package dev.locus.core.agent

/**
 * Variables a shell line assigns, for [NetworkCommand] while it reads that line (and any `sh -c` string in
 * it): leading `VAR=value` assignments and `export`, `declare`, `local`, `readonly` and `typeset` ones. They
 * let a `$VAR` be judged by its value where that matters: a socket path (`D=/dev/tcp; … > $D/h/80`, [socket])
 * and a loopback port ([Loopback]: `PORT=8080; curl localhost:$PORT`, but not `PORT=1@evil.example`). A value
 * set any other way (`read`, a loop, a sourced file, the environment) isn't known.
 */
internal object LineVars {
    private val frames = ThreadLocal.withInitial { ArrayDeque<Map<String, String>>() }

    /** Runs [block] with the assignments of [commands] known, on top of the lines it is read inside. */
    fun <T> with(commands: List<SimpleCommand>, block: () -> T): T {
        val stack = frames.get()
        stack.addLast(assignments(commands))
        return try {
            block()
        } finally {
            stack.removeLast()
        }
    }

    /** The value [name] is assigned in the lines being read, the innermost first; null when none assigns it. */
    fun value(name: String): String? = frames.get().lastOrNull { name in it }?.get(name)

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
     * The socket path [word] reaches through a variable: one whose value in this line is `/dev/tcp`-like, or a
     * word that goes on to `/tcp/`, `/udp/` or `/inet` after a variable (`$X/tcp/h/80`). Null when there is none.
     */
    fun socket(word: String): NetworkCommand.Reach? {
        val at = word.indexOf(ShellText.VAR)
        if (at < 0) return null
        val after = ShellText.plain(word.substring(at))
        val path = SOCKETS.firstOrNull { (_, marker) -> marker in after }?.first
            ?: names(word).firstNotNullOfOrNull { n -> value(n)?.let { v -> SOCKETS.firstOrNull { (p, _) -> p in v }?.first } }
        return path?.let { NetworkCommand.Reach(it) }
    }

    private fun assignments(commands: List<SimpleCommand>): Map<String, String> = buildMap {
        commands.forEach { c ->
            val leading = c.words.takeWhile { ASSIGNMENT.matches(it) }
            val declared = c.words.getOrNull(leading.size)?.takeIf { it in DECLARE }?.let { c.words.drop(leading.size + 1).filter { w -> ASSIGNMENT.matches(w) } }
            (leading + declared.orEmpty()).forEach { put(it.substringBefore('=').removeSuffix("+"), ShellText.plain(it.substringAfter('='))) }
        }
    }

    /** Socket paths, and what a word holds after a variable when it names one. */
    private val SOCKETS = listOf("/dev/tcp" to "/tcp/", "/dev/udp" to "/udp/", "/inet" to "/inet")

    private val DECLARE = setOf("export", "declare", "typeset", "local", "readonly")
    private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*\\+?=.*", RegexOption.DOT_MATCHES_ALL)
}
