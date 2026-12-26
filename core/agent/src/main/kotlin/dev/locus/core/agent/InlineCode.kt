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
            in AWKS -> awk(args)
            // `sed "$S"`: a variable's script isn't written down.
            "sed", "gsed" -> sedScripts(args).any { ShellText.VAR in it || ShellText.MARK in it || SedScript.runsProgram(it) }
            "sqlite3", "sqlite" -> sqlite(args)
            in VIMS -> vim(name, args)
            else -> false
        }
    }

    private val AWKS = setOf("awk", "gawk", "mawk", "nawk")

    /** The tools whose arguments are an inline program, read here. */
    val NAMES: Set<String> get() = AWKS + VIMS + setOf("sed", "gsed", "sqlite3", "sqlite")

    /**
     * awk runs a program with `system()`, a pipe to or from a command (`print | "sh"`, `"date" | getline`,
     * `|&`), or an extension it loads (`@load`), read by [AwkProgram]. An option Locus doesn't
     * know (`-W…`, `-l`, a long option's abbreviation such as `--sourc`) or a program file (`-f`, `-E`,
     * `-i` other than `inplace`) makes it a command Locus can't read.
     */
    private fun awk(args: List<String>): Boolean = awkPrograms(args)?.any(AwkProgram::runs) ?: true

    /**
     * awk's inline programs: each `-e` or `--source` value (attached or in the next word), or else its first
     * plain word, after the options and their values (`-F'|'`, `-v x=1`, `-i inplace`). Null when an option
     * isn't one Locus knows or a program comes from a file.
     */
    private fun awkPrograms(args: List<String>): List<String>? {
        val reader = AwkReader(args)
        while (reader.more()) reader.step()
        return reader.programs.takeUnless { reader.unreadable }
    }

    /** Reads awk's arguments one option at a time. */
    private class AwkReader(private val args: List<String>) {
        val programs = mutableListOf<String>()
        var unreadable = false
        private var i = 0
        private var plain = false

        fun more() = !unreadable && !plain && i < args.size

        fun step() {
            val a = args[i]
            when {
                a == "--" -> program(args.getOrNull(i + 1)).also { plain = true }
                !a.startsWith("-") || a == "-" -> program(a).also { plain = true }
                a.startsWith("--") -> long(a)
                else -> short(a)
            }
        }

        /** The first plain word is the program unless `-e` or `--source` gave one. */
        private fun program(a: String?) {
            if (programs.isEmpty()) programs += a.orEmpty()
        }

        private fun long(a: String) {
            val name = a.substringBefore('=')
            val value = if ('=' in a) a.substringAfter('=') else args.getOrNull(i + 1)
            i += if ('=' in a || name in AWK_LONG_FLAGS) 1 else 2
            when (name) {
                "--source" -> programs += value.orEmpty()
                "--include" -> unreadable = value != "inplace"
                in AWK_LONG_VALUED, in AWK_LONG_FLAGS -> Unit
                else -> unreadable = true
            }
        }

        /** A bundle of short options: flags, then at most one letter whose value is the rest of the word or the next one. */
        private fun short(a: String) {
            val at = a.drop(1).indexOfFirst { it !in AWK_FLAGS } + 1
            val letter = a.getOrNull(at).takeIf { at > 0 }
            val rest = a.substring((at + 1).coerceAtMost(a.length))
            val value = rest.ifEmpty { args.getOrNull(i + 1) }
            i += if (letter != null && rest.isEmpty()) 2 else 1
            when (letter) {
                null, 'F', 'v' -> Unit
                'e' -> programs += value.orEmpty()
                'i' -> unreadable = value != "inplace"
                else -> unreadable = true
            }
        }
    }

    /** gawk's short options without a value. */
    private const val AWK_FLAGS = "bcCgnNOPrsStVMh"
    private val AWK_LONG_VALUED = setOf("--field-separator", "--assign")
    private val AWK_LONG_FLAGS = setOf(
        "--posix", "--traditional", "--compat", "--re-interval", "--characters-as-bytes", "--sandbox", "--use-lc-numeric", "--version", "--help",
        "--copyright", "--non-decimal-data", "--bignum", "--optimize", "--no-optimize", "--lint-old", "--gen-pot",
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
        a.startsWith("--") -> sedLong(a, next)
        a.startsWith("-") -> sedBundle(a, next)
        else -> null to 1
    }

    /** A long option, which may be shortened (`--expr=x`, `--line 5`); its value is after `=` or the next word. */
    private fun sedLong(a: String, next: String?): Pair<String?, Int> {
        val option = SED_VALUED.firstOrNull { (name, shortest) -> a.substringBefore('=').let { name.startsWith(it) && it.length >= shortest } }?.first
        val used = if (option == null || '=' in a) 1 else 2
        return when (option) {
            "--expression" -> (if ('=' in a) a.substringAfter('=') else next) to used
            "--file" -> SCRIPT_FILE to used
            else -> null to used
        }
    }

    /** sed's long options with a value, each with the length of its shortest form that is no other option's. */
    private val SED_VALUED = listOf("--expression" to "--e".length, "--file" to "--fi".length, "--line-length" to "--l".length)

    /**
     * `-ne x`, `-nex`, `-nf x.sed`, `-nl 5`: an `e`, `f` or `l` in a bundle takes the rest of the word or the next
     * one; after `i` the rest is in-place's suffix, so a letter there isn't an option.
     */
    private fun sedBundle(a: String, next: String?): Pair<String?, Int> {
        val letters = a.drop(1).takeWhile { it != 'i' }
        val at = letters.indexOfFirst { it in "efl" }
        val attached = a.drop(at + 2)
        val used = if (at >= 0 && attached.isEmpty()) 2 else 1
        return when (letters.getOrNull(at)) {
            'e' -> (attached.ifEmpty { next }) to used
            'f' -> SCRIPT_FILE to used
            else -> null to used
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
