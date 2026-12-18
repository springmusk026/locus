package dev.locus.core.agent

/**
 * Tools whose arguments are a small program that can run another one, for [NetworkCommand]: awk's
 * `system()` and pipes, sed's `e` command and `e` and `w` flags, sqlite3's `.shell` and `.system`, vim's
 * `-c '!…'`. Such a command counts as one Locus can't read; plain uses (`awk '{print $1}'`, `sed -n 1,20p`,
 * `sed -i 's/a/b/'`) stay local. A program read from a file (`awk -f x.awk`, `sed -f x.sed`) isn't read.
 */
internal object InlineCode {
    fun reach(name: String, args: List<String>): NetworkCommand.Reach? = NetworkCommand.UNREADABLE.takeIf {
        when (name) {
            in AWKS -> args.joinToString(" ").let { text -> AWK_RUNS.any { it.containsMatchIn(text) } }
            "sed", "gsed" -> sedScripts(args).any(SedScript::runsProgram)
            "sqlite3", "sqlite" -> sqlite(args)
            in VIMS -> vim(name, args)
            else -> false
        }
    }

    private val AWKS = setOf("awk", "gawk", "mawk", "nawk")

    /** awk text that runs a program: `system()`, a pipe to or from a string or command (`print | "sh"`, `"date" | getline`), loading an extension. */
    private val AWK_RUNS = listOf(
        Regex("system\\s*\\("), Regex("\\|&"), Regex("\\|\\s*getline"), Regex("\"\\s*\\|"), Regex("\\|\\s*\""),
        Regex("printf?\\b[^;}\\n|]*+\\|(?!\\|)"), Regex("@load"), Regex("(^|\\s)(-l|--load)"),
    )

    /**
     * sed's inline scripts: each `-e` value (`-e x`, `-ex`, `-ne x`, `--expression=x`), or else its first plain
     * word. A script file (`-f x.sed`, `--file=x.sed`) isn't read, and with one the first plain word is input.
     */
    private fun sedScripts(args: List<String>): List<String> {
        val scripts = mutableListOf<String>()
        var plain: String? = null
        var i = 0
        while (i < args.size) {
            val a = args[i]
            val (script, used) = sedOption(a, args.getOrNull(i + 1))
            script?.let { scripts += it }
            if (plain == null && !a.startsWith("-")) plain = a
            i += used
        }
        return when {
            SCRIPT_FILE in scripts -> scripts.filter { it != SCRIPT_FILE }
            else -> scripts.ifEmpty { listOfNotNull(plain) }
        }
    }

    /** Stands for a script read from a file in [sedScripts]. */
    private const val SCRIPT_FILE = "\u0000file"


    /** The script sed option [a] (followed by [next]) gives, if any, and how many words it takes. */
    private fun sedOption(a: String, next: String?): Pair<String?, Int> = when {
        a == "--expression" || a == "-e" -> next to 2
        a.startsWith("--expression=") -> a.substringAfter('=') to 1
        a == "--file" -> SCRIPT_FILE to 2
        a.startsWith("--file=") -> SCRIPT_FILE to 1
        a == "-l" -> null to 2
        a.startsWith("-") && !a.startsWith("--") -> sedBundle(a, next)
        else -> null to 1
    }

    /**
     * `-ne x`, `-nex`, `-nf x.sed`: an `e` or `f` in a bundle takes the rest of the word or the next one; after
     * `i` the rest is in-place's suffix, so an `e` or `f` there isn't an option.
     */
    private fun sedBundle(a: String, next: String?): Pair<String?, Int> {
        val letters = a.drop(1).takeWhile { it != 'i' }
        val at = letters.indexOfFirst { it == 'e' || it == 'f' }
        val attached = a.drop(at + 2)
        val used = if (at >= 0 && attached.isEmpty()) 2 else 1
        return when {
            at < 0 -> null to 1
            letters[at] == 'f' -> SCRIPT_FILE to used
            else -> (attached.ifEmpty { next }) to used
        }
    }

    private val SQLITE_RUNS = Regex("(^|[\\s;])\\.(shell|system|load|once|output|excel|import|read|edit|cd)\\b|edit\\(", RegexOption.IGNORE_CASE)
    private val SQLITE_VALUED = setOf("-cmd", "-init", "-separator", "-newline", "-nullvalue", "-vfs", "-mmap", "-lookaside", "-pagecache", "-maxsize")

    /** sqlite3 runs a program with `.shell`, `.system`, `.once |cmd` and the like; with no SQL given, it reads commands from its input. */
    private fun sqlite(args: List<String>): Boolean {
        val plain = args.filterIndexed { i, a -> !a.startsWith("-") && args.getOrNull(i - 1) !in SQLITE_VALUED }
        val info = args.any { it == "-version" || it == "-help" || it == "--version" || it == "--help" }
        return args.any { SQLITE_RUNS.containsMatchIn(it) } || plain.size < 2 && !info
    }

    private val VIMS = setOf("vi", "vim", "nvim", "view", "ex", "rvim", "vimdiff", "gvim")

    /** Ex commands that run a program or code: `!`, `system()`, the language interfaces, `:terminal`, jobs, sourcing, `:execute`. */
    private val VIM_RUNS = Regex("!|system|py|lua|perl|rub|tcl|mz|term|job|chan|so|exe|call|norm|au|let|com|map", RegexOption.IGNORE_CASE)

    /** vim's `-c`, `--cmd` and `+cmd` commands run a program when they say so; ex mode and `-s`/`-S` read commands Locus doesn't see. */
    private fun vim(name: String, args: List<String>): Boolean {
        val commands = args.mapIndexedNotNull { i, a ->
            when {
                a == "-c" || a == "--cmd" -> args.getOrNull(i + 1)
                a.startsWith("+") -> a.drop(1)
                else -> null
            }
        }
        return name == "ex" || args.any { it in VIM_SCRIPTED } || commands.any { VIM_RUNS.containsMatchIn(it) }
    }

    private val VIM_SCRIPTED = setOf("-e", "-E", "-s", "-es", "-Es", "-S")
}
