package dev.locus.core.agent

/**
 * Whether a client's target is this phone's own loopback, for [NetworkClients]: the hosts `localhost`,
 * `127.x.y.z` (four decimal parts), `::1` (also `[::1]`) and `0.0.0.0`, with at most a port. Read strictly,
 * so anything else counts as another machine: `127.0.0.1.evil.example`, `localhost@evil.example` (the part
 * before `@` is a user name), `localhost.evil.example`, a decimal or hex address (`2130706433`, `0x7f.0.0.1`,
 * `127.1`), a glob (`{localhost,evil.example}`), or `x.localhost`, which some clients look up in DNS, where
 * the name itself carries data out.
 */
internal object Loopback {
    /**
     * Whether [target] (a URL, `host:port/path`, or a bare host; httpie's `:3000` when [shorthand]) names
     * loopback. Only `http` and `https` URLs count; `file://`, `ftp://` and the like don't.
     */
    fun url(raw: String, shorthand: Boolean = false, anyScheme: Boolean = false): Boolean {
        val target = ShellText.plain(raw)
        val scheme = SCHEME.find(target)
        val rest = scheme?.let { target.substring(it.range.last + 1) } ?: target
        val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }
        return when {
            scheme != null && !anyScheme && scheme.groupValues[1].lowercase() !in WEB -> false
            authority.any { it in "@\\" } -> false
            shorthand && scheme == null && SHORTHAND.matches(rest) -> true
            else -> hostPort(authority)
        }
    }

    /** `host`, `host:port`, `[::1]:port`. */
    private fun hostPort(authority: String): Boolean {
        val m = AUTHORITY.matchEntire(authority) ?: return false
        val host = m.groupValues[1]
        return port(m.groupValues[2]) && if (host.startsWith("[")) host == "[::1]" else host(host)
    }

    /**
     * A port as written: none, a number up to 65535, or a variable (`$PORT`, `${PORT}`, `${PORT:-8080}`) that this
     * line doesn't set, or only ever sets to a number ([LineVars.values]). Anything else may carry a host
     * (`PORT=1@evil.example`, `read PORT`).
     */
    fun port(raw: String): Boolean {
        val port = ShellText.plain(raw)
        val variable = VARIABLE_PORT.matchEntire(port)?.groupValues?.get(1)
        return when {
            variable != null -> LineVars.values(variable)?.all(::number) ?: false
            else -> port.isEmpty() || number(port)
        }
    }

    private fun number(port: String) = port.length in 1..MAX_PORT_DIGITS && port.all(Char::isDigit) && port.toInt() <= MAX_PORT

    private const val MAX_PORT_DIGITS = 5

    /** `$PORT`, `${PORT}`, `${PORT:-8080}`, `${PORT-8080}`, `${PORT:=8080}`: the name in group 1. */
    private val VARIABLE_PORT = Regex("\\$\\{?([A-Za-z_][A-Za-z0-9_]*)(?::?[-=][0-9]{1,5})?\\}?")

    /**
     * The URLs in [text]: each `scheme://…` up to whitespace, a quote or shell punctuation. Found from each
     * `://` with a walk back over the scheme's letters that stops at the previous URL, so the scan is linear.
     */
    fun urls(text: String): List<String> {
        val found = mutableListOf<String>()
        var from = 0
        var floor = 0
        while (from < text.length) {
            val at = text.indexOf("://", from)
            if (at < 0) break
            var start = at
            while (start > floor && text[start - 1].let { it.isLetterOrDigit() || it in "+.-" }) start--
            var end = at + SEPARATOR.length
            while (end < text.length && text[end] !in URL_END) end++
            if (start < at && text[start].isLetter()) found += text.substring(start, end)
            floor = end
            from = end.coerceAtLeast(at + 1)
        }
        return found
    }

    /** Whether [text] holds a URL whose host isn't loopback, whatever its scheme (`postgres://localhost/db` is loopback). */
    fun remoteUrl(text: String): Boolean = "://" in text && urls(text).any { !url(it, anyScheme = true) }

    private const val SEPARATOR = "://"
    private const val URL_END = " \t\n\r'\"`;|&()<>"

    /** Whether [host] is loopback, as nc takes it. */
    fun host(host: String): Boolean = host.lowercase().let { it in HOSTS || IPV4_LOOPBACK.matches(it) }

    /** Whether a server bound to [host] is reached from this phone only (`0.0.0.0` listens on every network). */
    fun bind(host: String): Boolean = host(host) && host != "0.0.0.0"

    private const val MAX_PORT = 65_535

    /** A host (or `[…]`) and at most a port of up to five digits. */
    private val AUTHORITY = Regex("(\\[[^\\]]*\\]|[^:\\[\\]]+)(?::([0-9]{0,5}|\\$[A-Za-z_][A-Za-z0-9_]*|\\$\\{[A-Za-z_][A-Za-z0-9_]*(?::?[-=][0-9]{1,5})?\\}))?")

    private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://")
    private val WEB = setOf("http", "https")
    private val HOSTS = setOf("localhost", "::1", "0.0.0.0")

    /** 127.0.0.0/8 in four decimal parts, each 0 to 255, no leading zeros. */
    private val IPV4_LOOPBACK = Regex("127(\\.(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])){3}")

    /** httpie's and xh's `:3000/path` and `:/path`: localhost. */
    private val SHORTHAND = Regex(":[0-9]{0,5}(/.*)?", RegexOption.DOT_MATCHES_ALL)
}
