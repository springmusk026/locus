package dev.locus.core.agent

import dev.locus.core.model.LocalNetwork
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

/** The part of a request, beside its path, query and fragment, that text the model chose can sit in ([Taint.disclosureText]). */
internal enum class RequestPart { ADDRESS, HOST_NAME, HEADERS }

/**
 * Whether a host name could carry data to whoever runs it: their name server sees every label in front of the name
 * they registered (docs/design/taint.md, "Disclosure").
 */
internal object HostName {
    /** One of these in front says what part of a site it is. One only, so it can't spell anything out. */
    private val ORDINARY_LABELS = setOf(
        "account", "accounts", "admin", "api", "app", "apps", "assets", "auth", "beta", "blog", "books", "calendar", "cdn", "chat", "cloud",
        "community", "console", "dashboard", "data", "dev", "developer", "developers", "docs", "download", "downloads", "drive", "files",
        "forum", "gist", "git", "gitlab", "help", "id", "images", "img", "learn", "login", "m", "mail", "maps", "media", "meet", "mobile",
        "music", "my", "news", "old", "packages", "photos", "pkg", "platform", "play", "plugins", "portal", "preview", "registry", "repo",
        "scholar", "search", "shop", "sso", "staging", "static", "status", "store", "studio", "support", "translate", "tv", "web", "wiki",
    ) + Locale.getISOLanguages()

    /** Two in front that go together: a language's mobile site, and a big provider's console. */
    private val ORDINARY_PAIRS = Locale.getISOLanguages().mapTo(HashSet()) { "$it.m" } + "console.cloud"

    /** A CDN's own domains, where it hands out names of several labels itself; a customer never sees one it wasn't given. */
    private val CDN_DOMAINS = setOf("akamai.net", "akamaiedge.net", "akamaihd.net", "akamaized.net", "edgekey.net", "edgesuite.net")

    private val ORDINARY_PORTS = setOf("", "80", "443", "3000", "5000", "8000", "8080", "8443", "8888")

    /**
     * Whether [host] (lower-case, without `www.`) has labels of its owner's making. What can't be told counts as
     * yes: a character that isn't one of a host name's (`\u3002`, which browsers read as a dot), or a name longer than
     * two labels when [suffixes] couldn't be read.
     */
    fun carriesData(host: String, suffixes: SuffixList = PublicSuffixes): Boolean {
        val labels = host.split('.', limit = 3)
        val name = when {
            labels.size == 3 && "${labels[0]}.${labels[1]}" in ORDINARY_PAIRS -> labels[2]
            labels[0] in ORDINARY_LABELS -> host.substringAfter('.')
            else -> host
        }
        return when {
            oddNumber(host) -> true
            LocalNetwork.isLocalHost(host) || LocalNetwork.isLoopback(host) -> false
            // The low half of an IPv6 address is its owner's to fill; an IPv4 address is somebody's one machine.
            isAddress(host) -> ':' in host
            !host.all { it.isLetterOrDigit() || it in ".-_" } -> true
            name.count { it == '.' } < 2 || CDN_DOMAINS.any { host.endsWith(".$it") } -> false
            else -> !suffixes.isSiteName(name)
        }
    }

    /** Whether [url], an address with the plain host [host], names a port that servers don't usually listen on. */
    fun carriesDataInPort(url: String, host: String): Boolean {
        val authority = url.substringAfter("://").takeWhile { it !in "/?#" }
        val port = authority.substringAfterLast(']').substringAfterLast(':', "")
        return port !in ORDINARY_PORTS && (oddNumber(host) || !LocalNetwork.isLocalHost(host))
    }

    /** An IPv4 address not written as four plain numbers (`3405803783`, `0xcb.0.113.7`, `010.0.0.1`): browsers read one in it, and it may be anywhere. */
    private fun oddNumber(host: String): Boolean = ':' !in host && NUMBER.matches(host.substringAfterLast('.')) && !IPV4.matches(host)

    private val NUMBER = Regex("[0-9]+|0[xX][0-9a-fA-F]*")
    private val IPV4 = Regex("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}")

    /** An IPv4 or IPv6 address rather than a name. */
    fun isAddress(host: String): Boolean = ':' in host || host.split('.').all { part -> part.isNotEmpty() && part.all { it in '0'..'9' } }
}

/**
 * The headers a fetch_url call adds. Ordinary ones, with a value programs really send, say nothing; any other name or
 * value is text the model chose, so after a private read it could be what was read. Values are matched whole against
 * short lists, since a free value of any length fits a PIN.
 */
internal object RequestHeaders {
    /** The headers in [args] as fetch_url sends them: the ordinary ones in one spelling and order, so neither says anything. */
    fun sent(args: JsonObject): List<Pair<String, String>> {
        val (known, others) = of(args).partition { (name, _) -> name.lowercase() in KNOWN }
        return known.map { (name, value) -> name.lowercase().split('-').joinToString("-") { it.replaceFirstChar(Char::uppercase) } to value }.sortedBy { it.first } + others
    }

    private fun of(args: JsonObject): List<Pair<String, String>> =
        (args["headers"] as? JsonObject)?.mapNotNull { (name, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { name to it } }.orEmpty()

    fun carryData(args: JsonObject): Boolean {
        val headers = of(args).map { (name, value) -> name.lowercase() to value }
        val kinds = headers.map { (name, _) -> if (name in VERSION_NAMES) "version" else name }
        // Each of these has many ordinary values: one is a choice, several together could spell something.
        val open = headers.count { (name, value) -> name in VERSION_NAMES || name == "user-agent" || (name == "accept-language" && value !in COMMON_LANGUAGES) }
        return open > 1 || kinds.distinct().size != kinds.size || headers.any { (name, value) -> !ordinary(name, value) }
    }

    private fun ordinary(name: String, value: String): Boolean = when {
        value.length > MAX_VALUE -> false
        name == "accept" -> value in ACCEPTS || value.removeSuffix("*/*").removeSuffix(" ").removeSuffix(",") in TYPES || value in TYPES
        name == "accept-language" -> LANGUAGE.matchEntire(value)?.let { it.groupValues[1] in LANGUAGE_TAGS } == true
        name == "user-agent" -> USER_AGENTS.any { it.matches(value) }
        name in VERSION_NAMES -> VERSION.matches(value)
        else -> value in FIXED[name].orEmpty()
    }

    private const val MAX_VALUE = 200
    private val COMMON_LANGUAGES = setOf("en", "en-US", "en-US,en;q=0.9", "en-US,en;q=0.5")

    private val TYPES = setOf(
        "*/*", "text/html", "text/plain", "text/markdown", "text/csv", "text/css", "text/xml", "text/calendar", "text/event-stream",
        "application/json", "application/ld+json", "application/geo+json", "application/activity+json", "application/x-ndjson",
        "application/xml", "application/xhtml+xml", "application/rss+xml", "application/atom+xml", "application/pdf",
        "application/octet-stream", "application/vnd.github+json", "application/vnd.github.v3+json", "application/vnd.api+json", "image/*",
    )

    /** What browsers and common HTTP libraries send. */
    private val ACCEPTS = setOf(
        "application/json, text/plain, */*",
        "text/html,application/xhtml+xml",
        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
    )

    private val FIXED = mapOf(
        "accept-encoding" to setOf("identity", "gzip", "gzip, deflate", "gzip, deflate, br", "gzip, deflate, br, zstd"),
        "cache-control" to setOf("no-cache", "no-store", "max-age=0"),
        "pragma" to setOf("no-cache"),
        "dnt" to setOf("1"),
        "upgrade-insecure-requests" to setOf("1"),
    )

    private val VERSION_NAMES = setOf("accept-version", "anthropic-version", "api-version", "notion-version", "stripe-version", "x-api-version", "x-github-api-version")

    private val KNOWN = FIXED.keys + VERSION_NAMES + setOf("accept", "accept-language", "user-agent")

    /** A number such as `3` or `v1.1`, or a recent date. */
    private val VERSION = Regex("v?[0-9]{1,2}(?:\\.[0-9])?|20(?:1[5-9]|2[0-9])-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12][0-9]|3[01])")

    /** `de`, `en-US`, `en-US,en;q=0.9`. */
    private val LANGUAGE = Regex("(([a-z]{2})(?:-[A-Z]{2})?)(?:, ?\\2;q=0\\.[59])?")
    private val LANGUAGE_TAGS: Set<String> by lazy { Locale.getAvailableLocales().mapTo(HashSet()) { it.toLanguageTag() } }

    private const val SYSTEMS = "Windows NT 10\\.0; Win64; x64|Macintosh; Intel Mac OS X 10[._]15(?:_7)?|X11; Linux x86_64|Linux; Android 10; K"

    /** A browser as it names itself now, or a common program with its version. */
    private val USER_AGENTS = listOf(
        Regex("Mozilla/5\\.0"),
        Regex("Mozilla/5\\.0 \\((?:$SYSTEMS)\\) AppleWebKit/537\\.36 \\(KHTML, like Gecko\\) Chrome/[0-9]{2,3}\\.0\\.0\\.0(?: Mobile)? Safari/537\\.36"),
        Regex("Mozilla/5\\.0 \\((?:$SYSTEMS); rv:([0-9]{2,3})\\.0\\) Gecko/20100101 Firefox/\\1\\.0"),
        Regex("Mozilla/5\\.0 \\((?:$SYSTEMS)\\) AppleWebKit/605\\.1\\.15 \\(KHTML, like Gecko\\) Version/[0-9]{2}\\.[0-9] Safari/605\\.1\\.15"),
        Regex("(?:curl/[78]|Wget/1|python-requests/2|okhttp/[45])\\.[0-9]{1,2}(?:\\.[0-9])?"),
    )
}
