package dev.locus.core.agent.tools

import dev.locus.core.agent.InlineCode
import dev.locus.core.agent.ShellText

/**
 * For [ReadCommands]: programs that look or change depending on their arguments, each with the check that its
 * arguments (quotes removed) only look. Where a program has few safe forms they are listed; where nearly every form is
 * safe, the ones that aren't are, with the shortened long options the program accepts (`--outp` for `--output`).
 */
internal object ReadArguments {
    val CHECKS: Map<String?, (List<String>) -> Boolean> = buildMap {
        // `env` prints the environment; with a word after it, it runs a program.
        put("env") { args -> args.all { it == "-0" || it == "--null" } }
        put("sort") { args -> args.none { short(it, "o") || long(it, "--o", "--co") } }
        // A second file is written to, and a pattern or a variable can name two.
        put("uniq") { args -> "--" !in args && args.none { a -> a.any { it in "*?[" || it == ShellText.VAR } } && operands(args, setOf("-f", "-s", "-w")) <= 1 }
        // `-R` writes a 00Tree.html in each folder.
        put("tree") { args -> args.none { short(it, "oR") || long(it, "--o") } }
        put("hostname") { args -> args.all { it in HOSTNAME_SHOWS } }
        put("date", ::date)
        put("dmesg") { args -> args.none { short(it, "cCDEn") || long(it, "--cl", "--con", "--rea") } }
        put("ss") { args -> args.none { short(it, "KD") || long(it, "--k", "--di") } }
        put("lsof") { args -> args.none { it.startsWith("-D") } }
        put("file") { args -> args.none { short(it, "C") || long(it, "--c") } }
        listOf("less", "more").forEach { p -> put(p) { args -> args.none { it.startsWith("+") || it.startsWith("--") || short(it, "oOk") } } }
        listOf("awk", "gawk", "mawk").forEach { p -> put(p, ::awk) }
        put("sed", ::sed)
        put("find") { args -> args.none { a -> FIND_ACTS.any(a::startsWith) } }
        put("journalctl") { args -> args.none { long(it, "--vac", "--rot", "--fl", "--syn", "--rel", "--sm", "--se", "--up", "--cursor-f") } }
        put("ip", ::ip)
        put("git", ::git)
        put("systemctl", verbs("status", "is-active", "is-enabled", "is-failed", "list-units", "list-unit-files", "list-timers", "show", "cat"))
        listOf("docker", "podman").forEach { put(it, verbs("ps", "logs", "images", "inspect", "stats", "version", "info", "top", "port")) }
        put("kubectl", verbs("get", "describe", "logs", "top", "version", "explain"))
        put("apt") { args -> verbs("list", "show", "policy", "search")(args) && args.none { short(it, "oc") || long(it, "--opt", "--conf") } }
        put("dpkg", verbs("-l", "-L", "-s", "--list", "--status"))
        put("npm", verbs("ls", "list", "view", "outdated"))
        put("pip") { args -> verbs("list", "show", "freeze")(args) && args.none { long(it, "--log") } }
        put("nginx") { args -> verbs("-t", "-T", "-v", "-V")(args) && args.none { it.startsWith("-s") || it.startsWith("-g") } }
        put("top", verbs("-b", "-bn1", "-n"))
    }

    /** Whether [word] makes git write what it shows to a file (`--output=x`), or show it through another program. */
    fun gitOutput(word: String): Boolean = long(word, "--ou", "--ext-d")

    private fun verbs(vararg verbs: String): (List<String>) -> Boolean = { it.firstOrNull() in verbs }

    /** [word] is a bundle of short options with one of [letters] in it (or in an attached value, which counts too). */
    private fun short(word: String, letters: String) = word.startsWith("-") && !word.startsWith("--") && word.any { it in letters }

    private fun long(word: String, vararg starts: String) = starts.any(word::startsWith)

    /** How many of [args] are files: not options, nor the number after one of [valued]. */
    private fun operands(args: List<String>, valued: Set<String>): Int =
        args.withIndex().count { (i, a) -> (a == "-" || !a.startsWith("-")) && !(args.getOrNull(i - 1) in valued && a.all(Char::isDigit)) }

    /** `date` shows the time in a format, or one given with `-d` or `-r`; any other word sets the clock. */
    private fun date(args: List<String>): Boolean =
        args.withIndex().all { (i, a) -> a in DATE_VALUED || DATE_SHOWS.matches(a) || args.getOrNull(i - 1) in DATE_VALUED }

    /** A program that neither runs another nor writes a file. `>` is also a comparison, which can't be told apart here. */
    private fun awk(args: List<String>): Boolean =
        InlineCode.reach("awk", args) == null && args.none { '>' in it || "inplace" in it || "/inet" in it }

    /**
     * Scripts given inline that run and write nothing, with no in-place editing (`-i`, BSD's `-I`) and no script from
     * a file. `-l` takes a number in GNU sed and nothing in BSD's, so which word is the script can't be told.
     */
    private fun sed(args: List<String>): Boolean = InlineCode.reach("sed", args) == null && args.all { a ->
        when {
            a.startsWith("--") -> a.substringBefore('=') in SED_LONG
            a.startsWith("-") -> a.takeWhile { it != 'e' }.none { it in "iIfl" }
            else -> true
        }
    }

    /** `ip [options] object [show|list|get …]`. */
    private fun ip(args: List<String>): Boolean {
        val rest = args.dropWhile { it in IP_OPTIONS }
        val verb = rest.getOrNull(1)
        // `ip link s` is `set`; for the others `s` is `show`.
        return rest.firstOrNull() in IP_OBJECTS && (verb == null || verb in IP_SHOWS || verb == "s" && rest[0] !in IP_LINK)
    }

    private fun git(args: List<String>): Boolean {
        val rest = args.drop(1)
        return args.none(::gitOutput) && when (args.firstOrNull()) {
            // A name on its own makes a branch; next to one of these it only picks what is listed.
            "branch" -> rest.all { it in BRANCH_LISTS || BRANCH_FORMAT.matches(it) || !it.startsWith("-") && rest.any(BRANCH_PICKS::contains) }
            "remote" -> rest.dropWhile { it == "-v" || it == "--verbose" }.firstOrNull().let { it == null || it == "show" || it == "get-url" }
            in GIT_READS -> true
            else -> false
        }
    }

    private val HOSTNAME_SHOWS = setOf(
        "-f", "-s", "-i", "-I", "-d", "-A", "-a", "-y", "--fqdn", "--long", "--short", "--ip-address", "--all-ip-addresses", "--domain", "--all-fqdns", "--alias",
    )
    private val DATE_VALUED = setOf("-d", "-ud", "-r", "-ur", "--date", "--reference")
    private val DATE_SHOWS = Regex("\\+.*|-[uR]+|-I[a-z]*|--(?:utc|universal|rfc-email|(?:iso-8601|rfc-3339|date|reference)(?:=.*)?)", RegexOption.DOT_MATCHES_ALL)
    private val FIND_ACTS = listOf("-delete", "-exec", "-ok", "-fprint", "-fls")
    private val SED_LONG = setOf(
        "--expression", "--quiet", "--silent", "--regexp-extended", "--null-data", "--zero-terminated", "--separate", "--unbuffered", "--posix", "--debug", "--sandbox",
    )
    private val IP_OPTIONS = setOf(
        "-br", "-brief", "-4", "-6", "-o", "-oneline", "-s", "-stats", "-statistics", "-d", "-details", "-j", "-json", "-p", "-pretty", "-c", "-color",
    )
    private val IP_OBJECTS = setOf("a", "addr", "address", "r", "route", "l", "link", "n", "neigh")
    private val IP_SHOWS = setOf("show", "sho", "sh", "list", "lis", "lst", "ls", "get")
    private val IP_LINK = setOf("l", "link")
    private val GIT_READS = setOf("status", "log", "diff", "show", "rev-parse", "describe", "ls-files", "blame")
    private val BRANCH_PICKS = setOf("--list", "--contains", "--no-contains", "--merged", "--no-merged", "--points-at")
    private val BRANCH_LISTS = BRANCH_PICKS + setOf("-l", "--all", "--remotes", "--verbose", "--show-current", "--no-color", "--ignore-case", "--no-column")
    private val BRANCH_FORMAT = Regex("-[arvi]+|--(?:color|column|sort|format|contains|no-contains|merged|no-merged|points-at)(?:=.*)?")
}
