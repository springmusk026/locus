package dev.locus.core.agent

/**
 * Whether an interpreter's inline code mentions the network or running another program, for
 * [Interpreters]. The whole code is read, strings and comments included (string contents can name
 * callables: `getattr(os, "system")`, `const_get("TCPSocket")`, `require("net")`), as identifier tokens:
 * a marker counts only as a whole word, not preceded or followed by a letter, digit or `_`, so
 * `const spawnCount = 1` stays local.
 *
 * Words only code uses ([HARD]: `socket`, `subprocess`, `posix_spawn`, `child_process`, `http`) count anywhere.
 * Everyday words ([SOFT]: `system`, `fetch`, `eval`, `exec`, `host`, `request`, `uri`, `binding`) count only as
 * code: called (`system(`, and in Perl, Ruby and Tcl `system "…"`), as an attribute (`os.system`, `.fetch`),
 * or named in a string a call loads or looks up (`require("net")`, `getattr(os, "system")`), so
 * `{"role": "system"}` and `platform.system()` stay local. `net` counts as a module (`net.connect`, `Net::HTTP`,
 * `node:net`). A pipe opened as a file counts (`open(F, "|cmd")`, `open("cmd|")`, `open(my $f, "-|", …)`), and so
 * do Lua's `os.execute`, Tcl's `exec`, a URL, `/dev/tcp`, `/dev/udp`, gawk's `/inet/`, and a backtick outside
 * JavaScript. Linear in the code's length. Code built from pieces (`"soc" + "ket"`) isn't seen.
 */
internal object InlineMarkers {
    fun mentions(family: String, code: String): Boolean {
        // An escape (`\x27`, `\u0027`, `\047`, `\n`) reads as a quote, so `require(\x27net\x27)` reads as `require('net')`.
        // A Perl substitution's text (`s|http://|https://|`) is data ([PerlText]).
        val lower = ESCAPE.replace((if (family == "perl") PerlText.empty(code) else code).lowercase(), "'")
        return RAW.any { it in lower } || family !in JS && '`' in code || family == "ruby" && RUBY_SHELL.containsMatchIn(lower) ||
            DENO.containsMatchIn(lower) || TOKEN.findAll(lower).any { marker(family, lower, it.value, it.range) } || PipedOpen.any(lower)
    }

    private fun marker(family: String, code: String, word: String, at: IntRange): Boolean = when {
        word in HARD || HARD_PREFIXES.any { word.startsWith(it) } -> true
        word == "exec" && family == "tclsh" -> true
        // `/x(y)/.exec(s)`, `app.exec()`: a method, not running a program (child_process and spawn count on their own).
        word == "exec" && family in METHOD_EXEC && preceded(code, at, ".") -> false
        // `urllib.parse` only parses; `urllib.request` and `urlopen` fetch.
        word == "urllib" -> URLLIB_FETCH.any { code.startsWith(it, at.last + 1) }
        word == "execute" -> preceded(code, at, "os.")
        word == "net" -> netModule(code, at)
        word in SOFT -> asCode(family, code, at)
        else -> false
    }

    /** `net.connect`, `Net::HTTP`, `net/http`, `node:net`, or `"net"` loaded by name. */
    private fun netModule(code: String, at: IntRange): Boolean {
        val after = code.getOrNull(at.last + 1)
        return after == '.' || after == '/' || code.startsWith("::", at.last + 1) || preceded(code, at, "node:") || loadedByName(code, at)
    }

    /** Whether [prefix] is written just before the word at [at]. */
    private fun preceded(code: String, at: IntRange, prefix: String): Boolean = at.first >= prefix.length && code.startsWith(prefix, at.first - prefix.length)

    /** An everyday word used as code: called, an attribute, or a name a call loads; `platform.system` is the OS's name. */
    private fun asCode(family: String, code: String, at: IntRange): Boolean {
        val before = code.substring((at.first - LOOKBACK).coerceAtLeast(0), at.first)
        val after = code.substring(at.last + 1, (at.last + 1 + LOOKAHEAD).coerceAtMost(code.length))
        val called = after.trimStart().startsWith("(") || family in BARE_CALLS && BARE_ARGUMENT.containsMatchIn(after)
        val attribute = before.endsWith(".") || before.endsWith("::") || before.endsWith("->")
        return !before.endsWith("platform.") && (called || attribute || loadedByName(code, at))
    }

    /** The word at [at] is the text of a string a call loads or looks up: `require("net")`, `getattr(os, "system")`. */
    private fun loadedByName(code: String, at: IntRange): Boolean =
        LOADED_BY_NAME.containsMatchIn(code.substring((at.first - LOOKBACK).coerceAtLeast(0), at.first))

    private const val LOOKBACK = 60
    private const val LOOKAHEAD = 8

    /** Families where a backtick starts a template literal rather than running a command. */
    private val JS = setOf("node", "nodejs", "bun", "deno")

    private val METHOD_EXEC = JS + setOf("python", "pypy")
    private val URLLIB_FETCH = listOf(".request", ".urlopen", ".urlretrieve", ".robotparser")

    /** Families that call without parentheses: `system "x"`, `exec "x"`. */
    private val BARE_CALLS = setOf("perl", "ruby", "tclsh")
    private val BARE_ARGUMENT = Regex("^\\s+[\"'\$\\[{]")

    private val RAW = listOf("://", "/dev/tcp", "/dev/udp", "/inet/")

    private val ESCAPE = Regex("\\\\(x[0-9a-f]{2}|u\\{[0-9a-f]+\\}|u[0-9a-f]{4}|[0-7]{1,3}|.)")

    /** An identifier: letters, digits and `_`, starting with a letter or `_`. */
    private val TOKEN = Regex("[a-z_][a-z0-9_]*")

    /** Ruby's `%x(…)` runs a command. */
    private val RUBY_SHELL = Regex("%x[^a-z0-9\\s]")

    /** Deno's own network and process calls. */
    private val DENO = Regex("\\bdeno\\.(connect|connecttls|listen|listentls|run|command|resolvedns|startTls)\\b", RegexOption.IGNORE_CASE)

    /** Code just before a string that names what a call loads or looks up. */
    private val LOADED_BY_NAME = Regex(
        "(require|import|from|__import__|import_module|require_relative|use|load|dofile|loadfile|getattr|const_get|send|public_send|__send__|" +
            "method|call_user_func|call_user_func_array|function_exists)\\s*\\(?\\s*([^()'\"]{0,30},\\s*)?['\"][\\w./:@-]*$",
    )

    /** Words that name a connection, a network module, or running a program or code, wherever they are. */
    private val HARD = setOf(
        "socket", "sockets", "socketserver", "tcpsocket", "udpsocket", "unixsocket", "tcpserver", "websocket", "http", "https", "http2", "httplib",
        "http_client", "urllib2", "urllib3", "urlopen", "urlretrieve", "requests", "httpx", "aiohttp", "xmlhttprequest", "axios", "undici",
        "dgram", "dns", "tls", "ssl", "curl", "curl_init", "curl_exec", "wget", "smtp", "smtplib", "ftp", "ftplib", "telnetlib", "smtpd", "aiosmtpd",
        "imaplib", "poplib", "nntplib", "xmlrpc", "paramiko", "lwp", "fsockopen", "pfsockopen", "stream_socket_client", "stream_socket_server",
        "open_connection", "create_connection", "getaddrinfo", "gethostbyname", "sendbeacon", "eventsource", "webbrowser", "open_uri",
        "subprocess", "popen", "popen2", "popen3", "open3", "spawn", "spawnsync", "spawn_sync", "create_subprocess_shell", "create_subprocess_exec",
        "fork_exec", "_posixsubprocess", "execsync", "execfile", "execfilesync", "child_process", "__import__", "importlib", "import_module", "pty",
        "ctypes", "cffi", "qx", "passthru", "shell_exec", "proc_open", "pcntl_exec", "call_user_func", "call_user_func_array", "create_function",
        "syscall", "ipc", "worker_threads",
    )

    /** Families of words: `spawnvp`, `execlp`, `posix_spawnp`. */
    private val HARD_PREFIXES = listOf("spawnv", "spawnl", "execv", "execl", "posix_spawn")

    /** Everyday words that count only as code ([asCode]). */
    private val SOFT = setOf("system", "fetch", "eval", "exec", "host", "request", "uri", "binding")
}
