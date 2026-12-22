package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A web page a turn read or found, for the Sources row under its reply (docs/design/web-sources.md). [url] is the
 * address as the call or result had it, [host] the site it is on (without `www.`) as it is shown ([HostDisplay]: a
 * label that could pass for another is in its `xn--` form), [title] the page's title when the result carried one.
 */
data class WebSource(val url: String, val host: String, val title: String?)

/**
 * The web pages a turn used, worked out from its stored calls and results only: nothing is fetched again and
 * nothing extra is stored (docs/design/web-sources.md).
 *
 * The rule: pages the turn opened come first, then pages its searches found, each in the order first seen.
 * - Opened: `fetch_url` GETs that returned HTML or text (at the address it ended on after redirects, the title from
 *   an HTML page's `# ` line), `web_read` (Firecrawl's address and title), and the results of the browser tools that
 *   show a page ([BROWSER_PAGE_TOOLS]), from the `Page:` and `URL:` header at the top of the page block only.
 * - Found: the numbered hits of `web_search`, read as blocks from the top; with `read_pages` only the first, since
 *   page text follows each hit and could imitate one. "No results." adds nothing.
 * - Left out: calls that failed, were refused or proposed, or have no result; addresses that aren't http(s), whose
 *   host isn't written plainly (user info, a missing `//`), or that are on this phone or the local network.
 * - The same page counts once ([key]); a later sighting only fills in a title the first lacked, or an https address
 *   for an http one. At most [MAX].
 */
object WebSources {
    /** The most a row lists: every page opened first, then as many search results as fit. */
    const val MAX = 20

    /** Titles longer than this are cut (the row ellipsizes well before). */
    const val MAX_TITLE = 200

    /** The browser tools whose results describe the page after them (core:browser's `BrowserPages.SHOWS_PAGE` is this set). */
    val BROWSER_PAGE_TOOLS = setOf(
        "browser_open", "browser_snapshot", "browser_click", "browser_type", "browser_select", "browser_fill_form",
        "browser_press_key", "browser_scroll", "browser_back", "browser_wait", "browser_tabs", "browser_dialog",
        "browser_upload", "browser_login", "browser_ask_user",
    )

    private const val MAX_URL = 2_048

    /** How much of an opened page's result is looked at for its title and address. */
    private const val HEAD_CHARS = 4_000

    /** How much of a search result is read: ten hits' titles, addresses and snippets fit well within it. */
    private const val SEARCH_CHARS = 16_000

    private val SKIPPED = setOf(
        ApprovalDecision.USER_DENIED, ApprovalDecision.POLICY_DENIED, ApprovalDecision.REVIEWER_DENIED,
        ApprovalDecision.INVALID_INPUT, ApprovalDecision.PROPOSED,
    )

    /** [calls]: the turn's calls in order, each with its result (null when none came). */
    fun of(calls: List<Pair<Part.ToolCall, Part.ToolResult?>>): List<WebSource> {
        val opened = mutableListOf<WebSource>()
        val found = mutableListOf<WebSource>()
        calls.forEach { (call, result) ->
            if (result == null || result.isError || result.decision in SKIPPED) return@forEach
            when {
                call.name == "web_search" -> found += searchHits(call, result.content)
                else -> openedPage(call, result.content)?.let { opened += it }
            }
        }
        return merge(opened + found)
    }

    /**
     * What makes two addresses the same page: the host without `www.`, a port other than the scheme's default,
     * the path without a trailing `/`, and the query. Scheme and fragment don't count. Null when [url] isn't a
     * plainly written http(s) address.
     */
    fun key(url: String): String? {
        val t = url.trim()
        val scheme = t.substringBefore(':', "").lowercase()
        val host = LocalNetwork.plainHostOf(t)?.removePrefix("www.")
        if ((scheme != "http" && scheme != "https") || host.isNullOrEmpty()) return null
        val afterScheme = t.substring(scheme.length + 1).trimStart('/')
        val authority = afterScheme.takeWhile { it != '/' && it != '?' && it != '#' }
        val port = authority.substringAfterLast(']', authority).substringAfter(':', "")
            .takeIf { it.isNotEmpty() && it != if (scheme == "https") "443" else "80" }
        val rest = afterScheme.substring(authority.length).substringBefore('#')
        val query = rest.substringAfter('?', "")
        return host + port?.let { ":$it" }.orEmpty() + rest.substringBefore('?').trimEnd('/') + if (query.isEmpty()) "" else "?$query"
    }

    private fun merge(all: List<WebSource>): List<WebSource> {
        val byKey = LinkedHashMap<String, WebSource>()
        all.forEach { s ->
            val k = key(s.url) ?: return@forEach
            val had = byKey[k]
            byKey[k] = if (had == null) s else {
                val secure = had.url.startsWith("http://", ignoreCase = true) && s.url.startsWith("https://", ignoreCase = true)
                had.copy(url = if (secure) s.url else had.url, title = had.title ?: s.title)
            }
        }
        return byKey.values.take(MAX)
    }

    private fun source(url: String, title: String?): WebSource? {
        val u = url.trim()
        // A page on this phone or the home network isn't a source to show (or to open from a tap).
        return LocalNetwork.plainHostOf(u)
            ?.takeIf { u.length <= MAX_URL && it.isNotEmpty() && key(u) != null && !LocalNetwork.isLoopback(it) && !LocalNetwork.isLocalHost(it) }
            ?.let { WebSource(u, HostDisplay.of(it.removePrefix("www.")).text, tidy(title, u)) }
    }

    private fun tidy(title: String?, url: String): String? =
        title?.replace(SPACES, " ")?.trim()?.takeIf { it.isNotEmpty() && it != url }?.take(MAX_TITLE)

    /** A page a call opened: fetch_url (a GET of a page), web_read or a browser tool's page. */
    private fun openedPage(call: Part.ToolCall, content: String): WebSource? {
        // The title and the page header sit at the top; a long page needn't be split whole on every transcript build.
        val raw = content.take(HEAD_CHARS).split('\n')
        return when (call.name) {
            "fetch_url" -> fetchPage(call, Envelopes.stripLines(raw))
            "web_read" -> webReadPage(call, Envelopes.stripLines(raw))
            in BROWSER_PAGE_TOOLS -> browserPage(raw)
            else -> null
        }
    }

    /**
     * fetch_url's page, from its `HTTP 200 · text/html · 900 bytes · from <final address>` line: only HTML or text
     * (an API's JSON isn't a page read), at the address it ended on. The title is the `# ` line htmlToText starts an
     * HTML page with.
     */
    private fun fetchPage(call: Part.ToolCall, lines: List<String>): WebSource? {
        val get = args(call)?.takeIf { (str(it, "method") ?: "GET").equals("GET", ignoreCase = true) }
        val parts = lines.firstOrNull()?.takeIf { it.startsWith("HTTP ") }?.split(" · ").orEmpty()
        val type = parts.getOrNull(1)?.lowercase().orEmpty()
        val html = "html" in type
        val final = parts.drop(2).lastOrNull { it.startsWith("from ") }?.removePrefix("from ")
        val title = if (html) lines.drop(1).firstOrNull { it.isNotBlank() }?.let(::heading) else null
        val url = get?.takeIf { html || type.startsWith("text/") }?.let { final ?: str(it, "url") }
        return url?.let { source(it, title) }
    }

    /** web_read's page: the result starts with `# <title>` and the address Firecrawl read under it (either may be missing). */
    private fun webReadPage(call: Part.ToolCall, lines: List<String>): WebSource? {
        val title = lines.firstOrNull()?.let(::heading)
        val final = lines.getOrNull(if (title != null) 1 else 0)?.trim()?.takeIf { ADDRESS.matches(it) }
        return (final ?: args(call)?.let { str(it, "url") })?.let { source(it, title) }
    }

    /**
     * A browser page: the `Page: <title>` and `URL: <address>` lines that open the page block (SnapshotFormat.header),
     * right after the untrusted marker or after the `Event:` lines and the blank line that follows them. Page text
     * further down can't stand in for it.
     */
    private fun browserPage(raw: List<String>): WebSource? {
        val at = pageHeaderAt(raw)
        val page = at?.let { raw.getOrNull(it) }?.takeIf { it.startsWith("Page:") }
        val url = at?.let { raw.getOrNull(it + 1) }?.takeIf { it.startsWith("URL: ") }
        return if (page != null && url != null) source(url.removePrefix("URL: "), page.removePrefix("Page:")) else null
    }

    /**
     * web_search's hits, as `Results from <service>:`, a blank line, then blocks of `1. <title>`, `   <address>`,
     * `   <snippet>` with a blank line between, numbered from 1. Reading stops at the first line that isn't one; with
     * `read_pages` after the first hit, whose page text follows it and could imitate more hits.
     */
    private fun searchHits(call: Part.ToolCall, content: String): List<WebSource> {
        val lines = Envelopes.stripLines(content.take(SEARCH_CHARS).split('\n'))
        val first = lines.indexOfFirst { it.isNotBlank() }
        if (first < 0 || !lines[first].startsWith("Results from ")) return emptyList()
        val readPages = args(call)?.let { (it["read_pages"] as? JsonPrimitive)?.content } == "true"
        val out = mutableListOf<WebSource>()
        var at = first + 1
        var n = 1
        var hit = hitAt(lines, at, n)
        while (hit != null) {
            source(hit.second, hit.first)?.let { out += it }
            at += HIT_LINES
            n++
            hit = if (readPages) null else hitAt(lines, at, n)
        }
        return out
    }

    private val ADDRESS = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("\\s+")
}

private val HIT_URL = Regex("^ {3}(https?://\\S+)$")

/** Lines in one search hit: the blank line before it, its title, its address and its snippet. */
private const val HIT_LINES = 4

/** Where a hit's snippet line is, counted from the blank line before it. */
private const val SNIPPET_LINE = 3

/** The hit numbered [n] whose blank line is at [at], as title and address; null when the lines there aren't one. */
private fun hitAt(lines: List<String>, at: Int, n: Int): Pair<String, String>? {
    val title = lines.getOrNull(at + 1)?.takeIf { it.startsWith("$n. ") }?.removePrefix("$n. ")
    val url = HIT_URL.matchEntire(lines.getOrNull(at + 2).orEmpty())?.groupValues?.get(1)
    val framed = lines.getOrNull(at)?.isEmpty() == true && lines.getOrNull(at + SNIPPET_LINE)?.startsWith("   ") == true
    return if (framed && title != null && url != null) title to url else null
}

/**
 * Where a browser result's page header starts: the line after the untrusted marker, or after the `Event:` lines and
 * the blank line that ends them. Null when the block starts any other way.
 */
private fun pageHeaderAt(raw: List<String>): Int? {
    val first = raw.indexOfFirst { it.trim() == Envelopes.OPEN } + 1
    var at = first
    while (first > 0 && raw.getOrNull(at)?.startsWith("Event: ") == true) at++
    return when {
        first == 0 -> null
        at == first -> at
        raw.getOrNull(at)?.isEmpty() == true -> at + 1
        else -> null
    }
}

/** A `# ` heading line's text; null for any other line. */
private fun heading(line: String): String? = line.trim().takeIf { it.startsWith("# ") }?.removePrefix("# ")

private fun args(call: Part.ToolCall): JsonObject? = runCatching { Json.parseToJsonElement(call.argumentsJson) as? JsonObject }.getOrNull()

private fun str(o: JsonObject, name: String): String? = (o[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
