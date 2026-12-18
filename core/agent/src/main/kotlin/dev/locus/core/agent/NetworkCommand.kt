package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase

/**
 * Whether a shell command looks like it reaches the network, for taint's gate on run_command and
 * linux_service_start ([Taint.reasonText], docs/design/taint.md, "Commands that reach the network"), and
 * for what counts as a plain local command's own output ([Taint.isLocalOutput]). The Linux workspace runs
 * under the app's own user, so nothing can block a command's network access; this reads the command
 * instead, so a tainted run asks before `curl …?d=$(cat notes.md)` runs.
 *
 * It reads words, not substrings ([ShellLexer]): `echo "curl is great"` runs echo. Each simple command of
 * the line counts, after its assignments and wrappers ([ShellWrappers]), and a `sh -c` string is read
 * in turn. A command reaches the network when it runs a network client, a subcommand that fetches or
 * publishes (`git push`, `npm install`, [GitCommand]), a package runner, an interpreter's inline code that
 * mentions sockets, HTTP or running a program ([Interpreters]), or names `/dev/tcp`, `/dev/udp` or a URL
 * anywhere. What it can't read counts too: a substitution, `eval`, a sourced file, a function, a runner
 * such as `watch` or `su -c`, a shell or interpreter reading its program from its input, a tool's inline
 * program that runs another ([InlineCode]), or a variable that names a program (`GIT_SSH_COMMAND`).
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
     * `find -exec`), or one that makes the reading fail counts as one Locus can't read.
     */
    // Nothing here should throw, but a crash would fail the call's whole authorization: unreadable asks instead.
    @Suppress("TooGenericExceptionCaught")
    fun reach(command: String): Reach? = if (command.length > MAX_LENGTH) {
        UNREADABLE
    } else {
        try {
            reach(command, 0)
        } catch (_: RuntimeException) {
            UNREADABLE
        } catch (_: StackOverflowError) {
            UNREADABLE
        }
    }

    private fun reach(command: String, depth: Int): Reach? {
        val commands = ShellLexer(command).commands()
        return if (commands == null || depth > MAX_DEPTH) UNREADABLE else commands.firstNotNullOfOrNull { simple(it, depth) }
    }

    private fun simple(c: SimpleCommand, depth: Int): Reach? =
        c.redirects.firstNotNullOfOrNull(::socket) ?: program(c.words, depth) ?: c.words.firstNotNullOfOrNull(::socket)
            ?: URL.takeIf { (c.words + c.redirects).any { "://" in it } }

    /** `/dev/tcp/host/port` and `/dev/udp/…` (bash opens a connection), gawk's `/inet/tcp/…`. */
    private fun socket(word: String): Reach? = SOCKET_PATHS.firstOrNull { "$it/" in word }?.let(::Reach)

    /** What the program of one simple command's [words] reaches, after its assignments and wrappers. */
    internal fun program(words: List<String>, depth: Int): Reach? {
        val argv = if (depth > MAX_DEPTH) null else ShellWrappers.strip(words)
        return if (argv == null) UNREADABLE else argv.firstOrNull()?.let { run(it, argv.drop(1), depth) }
    }

    private fun run(first: String, args: List<String>, depth: Int): Reach? {
        val label = first.substringAfterLast('/')
        val name = Interpreters.family(label)
        return when {
            name in TESTS -> null
            // `$TOOL x`, `cur? x`, `{curl,x}`, a word with spaces from xargs or a quote: which program runs isn't written down.
            UNWRITTEN.containsMatchIn(first) || name in OPAQUE || name in RUNNERS -> UNREADABLE
            name in DECLARE -> UNREADABLE.takeIf { args.any(ShellWrappers::setsRunner) }
            name in SHELLS -> shell(args, depth)
            name == "find" -> find(args, depth)
            name == "git" -> GitCommand.reach(args)
            name in Interpreters.NAMES -> Interpreters.reach(name, label, args, depth) ?: client(name, label, args)
            else -> InlineCode.reach(name, args) ?: client(name, label, args)
        }
    }

    /**
     * `sh -c '…'` is read in turn; a shell with no script, or with `-s`, reads one from its input, which
     * can't be read.
     */
    private fun shell(args: List<String>, depth: Int): Reach? {
        val flag = args.indexOfFirst { SHELL_C.matches(it) }
        if (flag >= 0) return args.drop(flag + 1).firstOrNull { !it.startsWith("-") }?.let { reach(it, depth + 1) } ?: UNREADABLE
        val stdin = args.any { it.startsWith("-") && !it.startsWith("--") && 's' in it }
        val script = args.filterIndexed { i, a -> !a.startsWith("-") && !a.startsWith("+") && args.getOrNull(i - 1) !in SHELL_VALUED }
        return if (stdin || script.isEmpty()) UNREADABLE else null
    }

    /** `find … -exec prog … \;` runs prog. */
    private fun find(args: List<String>, depth: Int): Reach? {
        val at = args.indexOfFirst { it in FIND_EXEC }
        if (at < 0) return null
        val rest = args.drop(at + 1)
        return program(rest.takeWhile { it != ";" && it != "+" }, depth + 1) ?: find(rest, depth + 1)
    }

    /** A network client, or a subcommand of [name] (called as [label]) that fetches or publishes. */
    private fun client(name: String, label: String, args: List<String>): Reach? {
        val sub = subcommand(name, args)
        return when {
            name in CLIENTS || name in CommandSafety.FETCHING -> Reach(label)
            // rsync between two local folders stays on the phone; `host:path` or `rsync://` doesn't.
            name == "rsync" && args.any { !it.startsWith("-") && ':' in it } -> Reach(label)
            name == "openssl" && args.firstOrNull() in OPENSSL_NETWORK -> Reach("$label ${args.first()}")
            sub != null -> Reach(if (sub.isEmpty()) label else "$label $sub")
            else -> null
        }
    }

    /**
     * The subcommand of [name] that fetches or publishes, if [args] runs one; empty when an option comes
     * before the first plain word (`npm --prefix d install`): that word may be the option's value, so which
     * subcommand runs can't be told, and it counts as fetching (as [CommandSafety.mayFetch] does).
     */
    private fun subcommand(name: String, args: List<String>): String? {
        val fetching = CommandSafety.FETCHING_SUBCOMMANDS[name].orEmpty() + MORE_SUBCOMMANDS[name].orEmpty()
        val at = args.indexOfFirst { !it.startsWith("-") }
        return when {
            fetching.isEmpty() || at < 0 -> null
            at > 0 -> ""
            else -> args[at].takeIf { it in fetching }
        }
    }

    private const val MAX_DEPTH = 8

    /** Longer than any command a person would read on a card (64 KB). */
    private const val MAX_LENGTH = 64 * 1024

    internal val UNREADABLE = Reach(null)
    private val URL = Reach(ApprovalLineText(ApprovalPhrase.REASON_NETWORK_URL))

    private val UNWRITTEN = Regex("[\$*?\\[\\]{}\\s]")

    private val SOCKET_PATHS = listOf("/dev/tcp", "/dev/udp", "/inet", "/inet4", "/inet6")

    /** Programs whose whole job is talking to another machine (DNS lookups and pings can carry data in the name they ask for). */
    private val CLIENTS = setOf(
        "curl", "wget", "wget2", "nc", "ncat", "netcat", "socat", "telnet", "ssh", "scp", "sftp", "sshpass", "mosh",
        "ftp", "tftp", "lftp", "aria2c", "axel", "http", "https", "xh", "httpie", "lynx", "links", "elinks", "w3m",
        "dig", "nslookup", "host", "drill", "ping", "ping6", "traceroute", "tracepath", "mtr", "whois", "nmap",
        "smbclient", "mail", "mailx", "sendmail", "mutt", "msmtp", "websocat", "grpcurl",
    )

    /** Fetching or publishing subcommands beyond [CommandSafety.FETCHING_SUBCOMMANDS] (which decides what output counts as fetched). */
    private val MORE_SUBCOMMANDS = mapOf(
        "npm" to setOf("publish", "unpublish", "login", "adduser", "ping", "dist-tag", "deprecate", "owner", "access", "token"),
        "pnpm" to setOf("publish", "login"),
        "yarn" to setOf("publish", "login"),
        "bun" to setOf("publish"),
        "uv" to setOf("publish"),
        "poetry" to setOf("publish"),
        "cargo" to setOf("publish", "login", "yank", "owner"),
        "apk" to setOf("add", "update", "upgrade", "fetch"),
        "apt" to setOf("install", "update", "upgrade", "dist-upgrade", "full-upgrade", "download", "source", "build-dep"),
        "apt-get" to setOf("install", "update", "upgrade", "dist-upgrade", "download", "source", "build-dep"),
        "conda" to setOf("install", "create", "update"),
        "hg" to setOf("clone", "pull", "push"),
        "svn" to setOf("checkout", "co", "update", "up", "commit", "ci"),
    )

    private val OPENSSL_NETWORK = setOf("s_client", "s_server", "s_time", "ocsp")

    /** `[ -d x ]`, `[[ … ]]`, `test`: they only test. */
    private val TESTS = setOf("[", "[[", "test")

    /** They run text or a file Locus never sees here, or define what a later word runs. */
    private val OPAQUE = setOf("eval", "source", ".", "trap", "function", "coproc", "alias")

    /** Builtins that set variables, checked for ones that run a program ([ShellWrappers.setsRunner]). */
    private val DECLARE = setOf("export", "declare", "typeset", "local", "readonly")

    /**
     * Programs that run another command in a way Locus doesn't read: as a string (`watch`, `su -c`,
     * `script -c`), from options of their own (`flock`, `chrt`, `start-stop-daemon`), or later (`at`, `entr`).
     */
    private val RUNNERS = setOf(
        "watch", "flock", "taskset", "chrt", "setuidgid", "envuidgid", "chpst", "softlimit", "setlock", "linux32", "linux64", "setarch",
        "script", "su", "runuser", "pkexec", "sg", "newgrp", "start-stop-daemon", "tcpsvd", "udpsvd", "unshare", "nsenter", "firejail",
        "bwrap", "parallel", "sem", "run-parts", "entr", "systemd-run", "chroot", "fakeroot", "strace", "ltrace", "gdb", "valgrind",
        "expect", "prlimit", "direnv", "tmux", "screen", "dtach", "ssh-agent", "dbus-run-session", "xvfb-run", "eatmydata", "nocache",
        "cpulimit", "chronic", "ifne", "rlwrap", "daemonize", "at", "batch", "crontab",
    )

    private val SHELLS = setOf("sh", "bash", "ash", "dash", "zsh", "ksh", "mksh")
    private val SHELL_C = Regex("-[A-Za-z]*c[A-Za-z]*")
    private val SHELL_VALUED = setOf("-o", "+o", "-O", "+O")

    private val FIND_EXEC = setOf("-exec", "-execdir", "-ok", "-okdir")
}
