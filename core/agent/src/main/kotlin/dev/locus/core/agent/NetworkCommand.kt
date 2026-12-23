package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase

/**
 * Whether a shell command looks like it reaches the network, for taint's gate on run_command and
 * linux_service_start ([Taint.reasonText], docs/design/taint.md, "Commands that reach the network"), and
 * for what counts as outside content ([isLocal]). The Linux workspace runs under the app's own user, so
 * nothing can block a command's network access; this reads the command instead, so a tainted run asks
 * before `curl …?d=$(cat notes.md)` runs.
 *
 * It reads words, not substrings ([ShellLexer]): `echo "curl is great"` runs echo. Each simple command of
 * the line counts, after its assignments and wrappers ([ShellWrappers]), and so does each command inside a
 * substitution; a `sh -c` string, a here-document fed to a shell, and the command a project runner runs
 * (`poetry run`, `bundle exec`, [ScriptRunners]) are read in turn. A variable where a subcommand or inline
 * code goes (`git "$x"`, `python3 -c "$C"`) can't be read. A command reaches the
 * network when it runs a network client to anything but this phone's loopback ([NetworkClients]), a
 * subcommand that fetches or publishes (`git push`, `npm install`, [GitCommand], [Subcommands],
 * [PackageRunners]), an interpreter's inline code that mentions sockets, HTTP or running a program
 * ([Interpreters]), names `/dev/tcp` or `/dev/udp`, or has a URL among the words of a program that
 * doesn't only treat it as text ([UrlArgs]).
 *
 * What it can't read is a [Reach] without a label ([Reach.unreadable]): `eval`, a function, a runner such
 * as `watch` or `su -c`, a shell or interpreter reading its program from a pipe or a file, a tool's inline
 * program that runs another ([InlineCode]), a variable that names a program (`GIT_SSH_COMMAND`), or a
 * substitution whose output decides what runs. Such a command asks in a tainted run; [reach] names a
 * network client or URL its text still shows ([NetworkHints]), so it taints, and otherwise its output
 * isn't counted as outside content by itself.
 *
 * A heuristic, not a sandbox: a script on disk (`./x.sh`, `python3 x.py`), a build tool that downloads,
 * or an obfuscated program can still reach the network unseen.
 */
object NetworkCommand {
    /**
     * What made a command look like it reaches the network: [label] is a program ("curl", "git push"), a
     * path ("/dev/tcp"), or a phrase Locus words in the user's language ("a URL"). Null when the command
     * couldn't be read at all ([unreadable]).
     */
    data class Reach(val label: Any?) {
        val unreadable: Boolean get() = label == null
        val english: String? get() = (label as? ApprovalLineText)?.english ?: label?.toString()
    }

    /**
     * Why [command] looks like it reaches the network, or null when it reads as a local command. Safe on
     * any input: a command over [MAX_LENGTH], nested deeper than [MAX_DEPTH] (`sh -c`, `python3 -m`,
     * `find -exec`, substitutions), or one that makes the reading fail counts as one Locus can't read.
     */
    // Nothing here should throw, but a crash would fail the call's whole authorization: unreadable asks instead.
    @Suppress("TooGenericExceptionCaught")
    fun reach(command: String): Reach? {
        val read = if (command.length > MAX_LENGTH) {
            UNREADABLE
        } else {
            try {
                line(command, 0)
            } catch (_: RuntimeException) {
                UNREADABLE
            } catch (_: StackOverflowError) {
                UNREADABLE
            }
        }
        // Unreadable, but naming a network client or a URL: it taints ([NetworkHints]).
        return if (read?.unreadable == true) NetworkHints.of(command) ?: read else read
    }

    /**
     * Whether [command]'s output is the workspace's own rather than outside content ([Taint.isLocalOutput],
     * [RuleHooks.isLocal]): true unless it positively reaches the network. A command Locus can't read
     * still asks in a tainted run ([Taint.reasonText]), but doesn't taint by itself.
     */
    fun isLocal(command: String): Boolean = reach(command)?.unreadable != false

    /** What the shell line [command] reaches, read [depth] levels down. */
    internal fun line(command: String, depth: Int): Reach? {
        val commands = if (depth > MAX_DEPTH) null else ShellLexer(command, depth).commands()
        return if (commands == null) UNREADABLE else LineVars.with(commands) { best(commands.map { simple(it, depth) }) }
    }

    /** The first of [reaches] that names what reaches the network, else the first that can't be read. */
    internal fun best(reaches: List<Reach?>): Reach? = reaches.firstOrNull { it?.label != null } ?: reaches.firstOrNull { it != null }

    private fun simple(c: SimpleCommand, depth: Int): Reach? = best(
        listOf(
            c.redirects.firstNotNullOfOrNull { socket(it) ?: LineVars.socket(it) },
            program(c.words, depth, c.program),
            c.words.firstNotNullOfOrNull { socket(it) ?: LineVars.socket(it) },
            // `> $(…)` and `> "$OUT"`: where the output goes is what the substitution or variable holds; `>> ~/.curlrc`
            // changes where a client connects.
            UNREADABLE.takeIf { c.redirects.any { ShellText.MARK in it || it.startsWith(ShellText.VAR) || ConfigWrites.path(it) } },
        ),
    )

    /** `/dev/tcp/host/port` and `/dev/udp/…` (bash opens a connection), gawk's `/inet/tcp/…`. */
    private fun socket(word: String): Reach? = SOCKET_PATHS.firstOrNull { "$it/" in word }?.let(::Reach)

    /**
     * What the program of one simple command's [words] reaches, after its assignments and wrappers.
     * [stdin]: the here-document it reads, when that is its whole input ([SimpleCommand.program]).
     */
    internal fun program(words: List<String>, depth: Int, stdin: String? = null): Reach? {
        val stripped = if (depth > MAX_DEPTH) null else ShellWrappers.read(words)
        val argv = stripped?.argv
        val past = stripped?.pastRunner
        val reach = when {
            // Unreadable because of a variable that runs a program, unless what runs reaches the network anyway.
            past != null -> past.firstOrNull()?.let { run(ShellWrappers.programWord(it), past.drop(1), depth, stdin, false) }?.takeIf { it.label != null } ?: UNREADABLE
            argv == null -> UNREADABLE
            argv.isEmpty() -> null
            else -> run(ShellWrappers.programWord(argv.first()), argv.drop(1), depth, stdin, stripped.direct)
        }
        // `U=https://evil.example python3 x.py`: the address is handed to the program.
        return if (stripped?.remoteAssignment == true && reach?.label == null) URL else reach
    }

    /** What [word] run with [args] reaches, or a URL among its words ([UrlArgs]); [direct]: see [ShellWrappers.read]. */
    private fun run(word: String, args: List<String>, depth: Int, stdin: String?, direct: Boolean): Reach? {
        val name = Interpreters.family(word.substringAfterLast('/'))
        return when {
            name in TESTS -> null
            ConfigWrites.writes(name, args) -> UNREADABLE
            // `git "$x" origin`, `pip $'install' x`: which subcommand runs isn't written down.
            Subcommands.variable(name, args) -> UNREADABLE
            // An unreadable command's URL or client is named by [NetworkHints], which prefers the client.
            else -> read(word, args, depth, stdin, direct) ?: UrlArgs.reach(name, word, args)
        }
    }

    private fun read(word: String, args: List<String>, depth: Int, stdin: String?, direct: Boolean): Reach? {
        val label = word.substringAfterLast('/')
        val name = Interpreters.family(label)
        return when {
            // `$TOOL x`, `cur? x`, `{curl,x}`, `$(…) x`, a word with spaces from xargs or a quote: which program runs isn't written down.
            UNWRITTEN.containsMatchIn(word) || Substitutions.decide(name, args) -> UNREADABLE
            name in BUILTINS -> Runners.reach(name, args)
            name in Shells.NAMES || name == "find" -> Shells.read(name, args, depth, stdin)
            name == "git" -> GitCommand.reach(args)
            name in Interpreters.NAMES -> Interpreters.reach(name, label, args, depth, stdin) ?: client(name, label, args, depth)
            name in NetworkClients.NAMES -> NetworkClients.reach(name, label, args, direct)
            else -> ProgramOptions.reach(name, args, depth) ?: InlineCode.reach(name, args) ?: client(name, label, args, depth)
        }
    }

    /** A network client, a package runner, or a subcommand of [name] (called as [label]) that fetches or publishes. */
    private fun client(name: String, label: String, args: List<String>, depth: Int): Reach? = when {
        name in PackageRunners.NAMES -> PackageRunners.reach(name, label, args, depth)
        name in ScriptRunners.NAMES -> ScriptRunners.reach(name, label, args, depth)
        name in CLIENTS || name in CommandSafety.FETCHING -> Reach(label)
        // rsync between two local folders stays on the phone; `host:path` or `rsync://` doesn't.
        name == "rsync" && args.any { !it.startsWith("-") && ':' in it } -> Reach(label)
        name == "openssl" && args.firstOrNull() in OPENSSL_NETWORK -> Reach("$label ${args.first()}")
        else -> Subcommands.reach(name, label, args)
    }

    internal const val MAX_DEPTH = 8

    /** Longer than any command a person would read on a card (64 KB). */
    private const val MAX_LENGTH = 64 * 1024

    internal val UNREADABLE = Reach(null)
    internal val URL = Reach(ApprovalLineText(ApprovalPhrase.REASON_NETWORK_URL))

    internal val UNWRITTEN = Regex("[\$*?\\[\\]{}\\s]")

    private val SOCKET_PATHS = listOf("/dev/tcp", "/dev/udp", "/inet", "/inet4", "/inet6")

    /** Programs whose whole job is talking to another machine (DNS lookups and pings can carry data in the name they ask for). */
    internal val CLIENTS = setOf(
        "telnet", "socat", "ssh", "scp", "sftp", "sshpass", "mosh", "ftp", "tftp", "lftp", "aria2c", "axel", "lynx", "links", "elinks", "w3m",
        "dig", "nslookup", "host", "drill", "ping", "ping6", "traceroute", "tracepath", "mtr", "whois", "nmap",
        "smbclient", "mail", "mailx", "sendmail", "mutt", "msmtp", "websocat", "grpcurl", "yt-dlp", "youtube-dl", "gallery-dl", "rclone",
    )

    private val OPENSSL_NETWORK = setOf("s_client", "s_server", "s_time", "ocsp")

    /** `[ -d x ]`, `[[ … ]]`, `test`: they only test. */
    private val TESTS = setOf("[", "[[", "test")

    /** They run text Locus never sees here, or define what a later word runs; `source` and `.` of a plain file are read ([Runners]). */
    private val OPAQUE = setOf("eval", "source", ".", "trap", "function", "coproc", "alias")

    /** Builtins that run text Locus doesn't see, set variables ([Runners.DECLARE]), and [Runners]. */
    private val BUILTINS = OPAQUE + Runners.DECLARE + Runners.NAMES
}
