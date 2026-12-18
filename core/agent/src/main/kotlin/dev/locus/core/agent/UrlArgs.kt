package dev.locus.core.agent

/**
 * URLs in a command's words, for [NetworkCommand]: a word with `://` counts as reaching the network ("a
 * URL"), whatever the program (`python3 scrape.py https://…`, `poetry run curl https://…`, `docker run img
 * https://…`), except for programs that only treat it as text and never fetch: `grep`, `sed`, `echo`,
 * `cat`, `jq` and the like ([DATA_ONLY]), and URLs to this phone's loopback (`pytest --base-url http://localhost:8000`,
 * `psql postgres://localhost/db`, [Loopback.remoteUrl]), and git subcommands that only write a message or search history
 * (`git commit -m`, `git log --grep`, `git grep`) or record a remote's address (`git remote add`,
 * `set-url`). Network clients judge their own URLs, so a loopback one stays local there ([NetworkClients]).
 */
internal object UrlArgs {
    /** The URL reach of [name] (written as [word]) run with [args], or null when no URL counts. */
    fun reach(name: String, word: String, args: List<String>): NetworkCommand.Reach? {
        val counts = name !in NetworkClients.NAMES && name !in DATA_ONLY && !(name == "git" && gitText(args))
        // An interpreter's inline code is read by [InlineMarkers]; the words around it are read here.
        val code = if (name in Interpreters.NAMES) Interpreters.codeParts(name, args) else emptyList()
        return NetworkCommand.URL.takeIf { counts && (args + word).any { w -> Loopback.remoteUrl(w) && code.none { w.endsWith(it) } } }
    }

    /** A git subcommand whose URLs are only text or local config. */
    private fun gitText(args: List<String>): Boolean {
        val at = GitCommand.subcommandIndex(args) ?: return false
        val rest = args.drop(at + 1)
        return when (args.getOrNull(at)) {
            in GIT_TEXT -> true
            "remote" -> rest.firstOrNull { !it.startsWith("-") } in setOf("add", "set-url") && rest.none { it == "-f" || it == "--fetch" }
            else -> false
        }
    }

    private val GIT_TEXT = setOf("commit", "tag", "notes", "log", "grep")

    /** Programs that only read or print text: a URL in their words is data. */
    private val DATA_ONLY = setOf(
        "grep", "egrep", "fgrep", "rg", "ag", "ack", "sed", "gsed", "echo", "printf", "cat", "head", "tail", "wc", "sort", "uniq", "cut", "tr", "jq",
        "yq", "diff", "comm", "column", "nl",
    )
}
