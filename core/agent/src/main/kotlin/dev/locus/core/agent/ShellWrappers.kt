package dev.locus.core.agent

/**
 * The leading words of a simple command that only set up how the real program runs: `VAR=value`
 * assignments, shell keywords (`then`, `do`, `!`), and wrappers such as `sudo -u x`, `env -i`,
 * `timeout 10`, `nohup`, `xargs -I {}` or `busybox`. [strip] drops them so [NetworkCommand] sees the
 * program that runs (`sudo -iu x wget y` runs wget).
 *
 * Each wrapper's options are read exactly as it reads them: letters bundled (`-iu root`), a value in the
 * same word or the next, long options with `=` or a separate value. An option Locus doesn't know for that
 * wrapper may take the next word as its value, so the program can't be told and the command counts as
 * one Locus can't read rather than a guess.
 */
internal object ShellWrappers {
    /**
     * A wrapper's options. [flags]: letters without a value; [valued]: letters whose value is the rest of the
     * word or the next word; [long]: long options, `--name` without a value, `--name=` with one (in the same
     * word after `=` or the next), `--name=?` with one only after `=`.
     */
    private class Wrapper(val flags: String = "", val valued: String = "", long: String = "") {
        val longFlags = long.split(' ').filter { it.isNotEmpty() && '=' !in it }.toSet()
        val longValued = long.split(' ').filter { it.endsWith("=") }.map { it.dropLast(1) }.toSet()
        val longAttached = long.split(' ').filter { it.endsWith("=?") }.map { it.dropLast(2) }.toSet()

        /** Letters whose value, if any, is only the rest of the word (`xargs -i`, `-e`, `-l`). */
        var attached = ""

        /** Letters that start a shell reading its input when no command follows (`sudo -s`, `sudo -i`). */
        var shell = ""

        /** Plain words after the options before the program (timeout's duration). */
        var positional = 0

        /** `nice -5`: a number as an option. */
        var numeric = false

        /** `env -` means `env -i`. */
        var dash = false
    }

    private val WRAPPERS: Map<String, Wrapper> = buildMap {
        put(
            "sudo",
            Wrapper(
                "ABEHiKklnPSsVvbN", "ugCDhprtUTR",
                "--askpass --background --bell --preserve-env=? --set-home --login --remove-timestamp --reset-timestamp --non-interactive " +
                    "--preserve-groups --stdin --shell --list --validate --user= --group= --close-from= --chdir= --chroot= --host= --prompt= " +
                    "--role= --type= --other-user= --command-timeout=",
            ).apply { shell = "si" },
        )
        put("doas", Wrapper("nsL", "uC").apply { shell = "s" })
        put("env", Wrapper("i0v", "uC", "--ignore-environment --null --debug --unset= --chdir=").apply { dash = true })
        put("nice", Wrapper("", "n", "--adjustment=").apply { numeric = true })
        put("ionice", Wrapper("t", "cnpPu", "--ignore --class= --classdata= --pid= --pgid= --uid="))
        put("timeout", Wrapper("vfp", "sk", "--verbose --foreground --preserve-status --signal= --kill-after=").apply { positional = 1 })
        put("stdbuf", Wrapper("", "ioe", "--input= --output= --error="))
        put(
            "xargs",
            Wrapper(
                "0rtpxo", "adEILnPs",
                "--null --no-run-if-empty --verbose --interactive --exit --open-tty --show-limits --arg-file= --delimiter= --max-args= " +
                    "--max-procs= --max-chars= --process-slot-var= --replace=? --eof=? --max-lines=?",
            ).apply { attached = "eil" },
        )
        put("exec", Wrapper("cl", "a"))
        put(
            "proot",
            Wrapper(
                "0VhLHP", "rbmwqkviRS",
                "--root-id --link2symlink --kill-on-exit --help --version --rootfs= --bind= --mount= --cwd= --pwd= --qemu= --kernel-release= --verbose=",
            ),
        )
        put("torsocks", Wrapper("idqh", "upaP", "--isolate --debug --quiet --user= --pass= --address= --port="))
        Wrapper("q", "f").let { put("proxychains", it); put("proxychains4", it) }
        put("setsid", Wrapper("cfw", "", "--ctty --fork --wait"))
        put("time", Wrapper("pavq", "of", "--portability --append --verbose --quiet --output= --format="))
        put("command", Wrapper("pvV"))
        listOf("nohup", "builtin", "busybox", "toybox").forEach { put(it, Wrapper()) }
    }

    private val KEYWORDS = setOf("!", "{", "}", "if", "then", "else", "elif", "while", "until", "do")

    private val ASSIGNMENT = Regex("([A-Za-z_][A-Za-z0-9_]*)\\+?=.*", RegexOption.DOT_MATCHES_ALL)

    /**
     * Variables that name a program something else runs, or code a shell or loader reads: setting one
     * (`GIT_SSH_COMMAND='nc h 1' git status`) runs what it says where the command doesn't show it.
     */
    private val RUNNING_VARS = setOf(
        "GIT_SSH_COMMAND", "GIT_SSH", "GIT_PROXY_COMMAND", "GIT_EXTERNAL_DIFF", "GIT_EDITOR", "GIT_SEQUENCE_EDITOR", "GIT_PAGER",
        "GIT_ASKPASS", "SSH_ASKPASS", "GIT_EXEC_PATH", "GIT_TEMPLATE_DIR", "EDITOR", "VISUAL", "PAGER", "MANPAGER", "BROWSER",
        "BASH_ENV", "ENV", "LD_PRELOAD", "LD_AUDIT", "LD_LIBRARY_PATH", "PROMPT_COMMAND", "NODE_OPTIONS", "PERL5OPT", "RUBYOPT",
        "PYTHONSTARTUP", "LESSOPEN",
    )

    /** Whether [word] is `VAR=value` for a variable in [RUNNING_VARS], or one of git's config variables (`GIT_CONFIG_*`). */
    fun setsRunner(word: String): Boolean =
        ASSIGNMENT.matchEntire(word)?.groupValues?.get(1)?.let { it in RUNNING_VARS || it.startsWith("GIT_CONFIG") } == true

    /**
     * [words] without their leading assignments, keywords and wrappers: the program and its arguments,
     * empty when nothing runs (`command -v curl` only prints where curl is). Null when what runs can't be
     * told: an option a wrapper has that Locus doesn't know, `env -S`, a program word that is xargs's
     * replace string, a shell started with no command, or a variable that runs a program ([setsRunner]).
     */
    fun strip(words: List<String>): List<String>? {
        var rest: List<String>? = words
        var program = false
        val replaces = mutableSetOf<String>()
        while (!program && !rest.isNullOrEmpty()) {
            val first = rest.first()
            val name = first.substringAfterLast('/')
            val wrapper = WRAPPERS[name]
            when {
                ASSIGNMENT.matches(first) -> rest = if (setsRunner(first)) null else rest.drop(1)
                first in KEYWORDS -> rest = rest.drop(1)
                wrapper == null -> program = true
                else -> rest = unwrap(name, rest.drop(1), wrapper, replaces)
            }
        }
        return rest?.takeUnless { it.firstOrNull() in replaces }
    }

    /** The words after [name]'s own options, or null when one of them isn't one Locus knows. */
    private fun unwrap(name: String, args: List<String>, wrapper: Wrapper, replaces: MutableSet<String>): List<String>? {
        val reader = OptionReader(wrapper)
        val read = reader.options(args)
        replaces += reader.replaces
        val rest = read?.let { args.drop(it + wrapper.positional) }
        return when {
            rest == null -> null
            name == "command" && args.take(read).any { 'v' in it || 'V' in it } -> emptyList()
            reader.shell && rest.isEmpty() -> null
            else -> rest
        }
    }

    /** Reads one wrapper's options, noting xargs's replace strings and whether a shell starts. */
    private class OptionReader(private val w: Wrapper) {
        val replaces = mutableSetOf<String>()
        var shell = false

        /** How many of [args] are the wrapper's options (up to and with `--`), or null when one isn't one [w] has. */
        fun options(args: List<String>): Int? {
            var i = 0
            var used: Int? = 0
            while (used != null && i < args.size && isOption(args[i])) {
                val a = args[i]
                used = if (a == "--") 1 else option(a, args.getOrNull(i + 1))
                i += used ?: 0
                if (a == "--") break
            }
            return i.takeIf { used != null }
        }

        private fun isOption(a: String) = a.startsWith("-") && (a != "-" || w.dash)

        /** How many words option [a] (followed by [next]) takes, or null when [w] has no such option. */
        private fun option(a: String, next: String?): Int? = when {
            a == "-" -> 1
            w.numeric && a.drop(1).all(Char::isDigit) -> 1
            a.startsWith("--") -> long(a)
            else -> short(a, next)
        }

        private fun long(a: String): Int? {
            val name = a.substringBefore('=')
            if (name == "--replace") replaces += if ('=' in a) a.substringAfter('=') else "{}"
            if (name == "--shell" || name == "--login") shell = true
            return when (name) {
                in w.longValued -> if ('=' in a) 1 else 2
                in w.longFlags, in w.longAttached -> 1
                else -> null
            }
        }

        private fun short(a: String, next: String?): Int? {
            var used: Int? = 1
            var j = 1
            while (j < a.length) {
                val c = a[j]
                val rest = a.substring(j + 1)
                j = if (c in w.flags) j + 1 else a.length
                when (c) {
                    in w.flags -> if (c in w.shell) shell = true
                    in w.attached -> if (c == 'i') replaces += rest.ifEmpty { "{}" }
                    in w.valued -> {
                        if (c == 'I') replaces += rest.ifEmpty { next.orEmpty() }
                        used = if (rest.isEmpty()) 2 else 1
                    }
                    else -> used = null
                }
            }
            return used
        }
    }
}
