package dev.locus.core.agent

/**
 * Options that make a tool run a program, for [NetworkCommand]: the ones [CommandSafety.runsProgram] refuses
 * for remembered commands (tar, zip, rg, sort, go), plus make's and rsync's. Where the option's value is a
 * command (`tar --checkpoint-action=exec=…`, `--to-command`, `--use-compress-program`/`-I`, `--info-script`/`-F`,
 * `--new-volume-script`, `--rsh-command`; `zip -TT`/`--unzip-command`; `rg --pre`; `sort --compress-program`;
 * `go -exec`/`-toolexec`; `rsync -e`/`--rsh`), it is read as a command line in turn. Any other such option
 * (`tar -T list`, `rg -z`, `go -modfile`), make's own makefile from the input or a string (`make -f -`, `-E`,
 * `--eval`) and a `SHELL=` for make, can't be read. A makefile on disk isn't read.
 */
internal object ProgramOptions {
    val NAMES = setOf("tar", "gtar", "bsdtar", "zip", "rg", "sort", "go", "make", "gmake", "rsync")

    fun reach(name: String, args: List<String>, depth: Int): NetworkCommand.Reach? = when {
        name !in NAMES -> null
        name == "make" || name == "gmake" -> NetworkCommand.UNREADABLE.takeIf { make(args) }
        // Each command line's reading, local (null) included; an option that runs something else can't be read.
        else -> NetworkCommand.best(commands(name, args).map { if (it == null) NetworkCommand.UNREADABLE else NetworkCommand.line(it, depth + 1) })
    }

    /** The command lines [args] give [name] to run; a null entry for an option that runs something that isn't one. */
    private fun commands(name: String, args: List<String>): List<String?> {
        val found = mutableListOf<String?>()
        args.forEachIndexed { i, a ->
            val next = args.getOrNull(i + 1)
            when {
                name == "rsync" -> rsync(a, next)?.let { found += it }
                name == "zip" -> zip(a, next)?.let { found += it }
                CommandSafety.runsProgram(name, a) -> found += value(name, a, next)
            }
        }
        return found
    }

    /** The command an option of [name] gives, or null when it runs something other than a command line, or nothing to read. */
    private fun value(name: String, a: String, next: String?): String? {
        val option = a.substringBefore('=')
        val given = if ('=' in a) a.substringAfter('=') else next
        return when {
            option == "--checkpoint-action" -> given?.takeIf { it.startsWith("exec=") }?.substringAfter('=') ?: NONE
            // `--checkpoint=N` is its own option, not an abbreviation of `--checkpoint-action`.
            option == "--checkpoint" -> NONE
            option in COMMAND_LONG -> given
            name in TARS && !a.startsWith("--") -> tarLetter(a, next)
            name == "go" && option.trimStart('-') in setOf("exec", "toolexec") -> given
            else -> null
        }
    }

    /** tar's `-I cmd`, `-Icmd`, `-xIzstd`, `-F cmd`: the value after the last letter that takes one. */
    private fun tarLetter(a: String, next: String?): String? {
        val at = a.indexOfFirst { it == 'I' || it == 'F' }
        return when {
            at < 0 -> null
            at == a.length - 1 -> next
            else -> a.substring(at + 1)
        }
    }

    /** zip's `-TT cmd`, `--unzip-command=cmd`; `-T` alone tests with unzip, here. */
    private fun zip(a: String, next: String?): String? = when {
        a == "-TT" -> next
        a.startsWith("--unzip-command") -> if ('=' in a) a.substringAfter('=') else next
        else -> null
    }

    /** rsync's `-e cmd`, `-ecmd`, `-avze cmd`, `--rsh=cmd`. */
    private fun rsync(a: String, next: String?): String? = when {
        a == "--rsh" -> next
        a.startsWith("--rsh=") -> a.substringAfter('=')
        a.startsWith("-") && !a.startsWith("--") && 'e' in a -> if (a.endsWith("e")) next else a.substringAfter('e')
        else -> null
    }

    /** make reads a makefile from its input or a string, or runs its recipes with another shell. */
    private fun make(args: List<String>): Boolean = args.withIndex().any { (i, a) ->
        val file = a == "-f" || a == "--file" || a == "--makefile"
        file && args.getOrNull(i + 1) == "-" || a == "-f-" || a == "--file=-" || a == "--makefile=-" || a == "-E" || a.startsWith("--eval") ||
            a.startsWith("-E") && !a.startsWith("--") || a.startsWith("SHELL=") || a.startsWith("MAKESHELL=") || a.startsWith(".SHELLFLAGS=")
    }

    /** Stands for an option that runs nothing (`--checkpoint-action=echo`): it is dropped. */
    private const val NONE = ""

    private val TARS = setOf("tar", "gtar", "bsdtar")

    /** Long options whose value is a command line. */
    private val COMMAND_LONG = setOf(
        "--to-command", "--use-compress-program", "--info-script", "--new-volume-script", "--rsh-command", "--rmt-command", "--pre", "--compress-program",
    )
}
