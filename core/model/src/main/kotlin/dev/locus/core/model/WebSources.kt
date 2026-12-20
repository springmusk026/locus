package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A web page a turn read or found, for the Sources row under its reply (docs/design/web-sources.md). [url] is the
 * address as the call or result had it, [host] the site it is on (without `www.`), [title] the page's title when
 * the result carried one.
 */
data class WebSource(val url: String, val host: String, val title: String?)

/**
 * The web pages a turn used, worked out from its stored calls and results only: nothing is fetched again and
 * nothing extra is stored (docs/design/web-sources.md).
 *
 * The rule: pages the turn opened come first, then pages its searches found, each in the order first seen.
 * - Opened: `fetch_url` GETs and `web_read` (the call's `url`, the title from the result's `# ` line), and every
 *   `browser_*` result that shows a page (its `Page:` and `URL:` lines, so a click that went somewhere counts).
 * - Found: each hit of `web_search` (its numbered title and the address under it). "No results." adds nothing.
 * - Left out: calls that failed, were refused or proposed, or have no result; addresses that aren't http(s) or
 *   whose host isn't written plainly (user info, a missing `//`), since the row shows the host as where it goes.
 * - The same page counts once ([key]); a later sighting only fills in a title the first lacked. At most [MAX].
 */
object WebSources {
    /** The most a row lists: every page opened first, then as many search results as fit. */
    const val MAX = 20

    /** Titles longer than this are cut (the row ellipsizes well before). */
    const val MAX_TITLE = 200

    private const val MAX_URL = 2_048

    /** How much of an opened page's result is looked at for its title and address. */
    private const val HEAD_CHARS = 4_000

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
                call.name == "web_search" -> found += searchHits(result.content)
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
            if (had == null) byKey[k] = s else if (had.title == null && s.title != null) byKey[k] = had.copy(title = s.title)
        }
        return byKey.values.take(MAX)
    }

    private fun source(url: String, title: String?): WebSource? {
        val u = url.trim()
        val host = LocalNetwork.plainHostOf(u)?.removePrefix("www.")
        if (u.length > MAX_URL || host.isNullOrEmpty() || key(u) == null) return null
        return WebSource(u, host, tidy(title, u))
    }

    private fun tidy(title: String?, url: String): String? =
        title?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() && it != url }?.take(MAX_TITLE)

    /** A page a call opened: fetch_url (GET), web_read or a browser tool's page. */
    private fun openedPage(call: Part.ToolCall, content: String): WebSource? {
        // The title and the page header sit at the top; a long page needn't be split whole on every transcript build.
        val lines = Envelopes.stripLines(content.take(HEAD_CHARS).split('\n'))
        return when {
            call.name == "fetch_url" -> args(call)?.takeIf { (str(it, "method") ?: "GET").equals("GET", ignoreCase = true) }
                ?.let { str(it, "url") }?.let { source(it, fetchTitle(lines)) }
            call.name == "web_read" -> args(call)?.let { str(it, "url") }?.let { source(it, heading(lines)) }
            call.name.startsWith("browser_") -> browserPage(lines)
            else -> null
        }
    }

    /** fetch_url's title: the `# ` line htmlToText starts an HTML page with, after the `HTTP 200 · text/html · …` line. */
    private fun fetchTitle(lines: List<String>): String? =
        if (lines.firstOrNull()?.let { it.startsWith("HTTP ") && "html" in it.lowercase() } == true) heading(lines.drop(1)) else null

    /** The first non-blank line, when it's a `# ` heading. */
    private fun heading(lines: List<String>): String? =
        lines.firstOrNull { it.isNotBlank() }?.trim()?.takeIf { it.startsWith("# ") }?.removePrefix("# ")

    /** A browser result's page: its `Page: <title>` line with `URL: <address>` right under it (SnapshotFormat.header). */
    private fun browserPage(lines: List<String>): WebSource? {
        val at = lines.indices.firstOrNull { i -> lines[i].startsWith("Page:") && lines.getOrNull(i + 1)?.startsWith("URL: ") == true }
        return at?.let { source(lines[it + 1].removePrefix("URL: "), lines[it].removePrefix("Page:")) }
    }

    /** web_search's hits: `1. <title>` with `   <address>` under it. */
    private fun searchHits(content: String): List<WebSource> {
        val lines = Envelopes.stripLines(content.split('\n'))
        return lines.indices.mapNotNull { i ->
            val title = HIT.matchEntire(lines[i])?.groupValues?.get(1) ?: return@mapNotNull null
            val url = HIT_URL.matchEntire(lines.getOrNull(i + 1).orEmpty())?.groupValues?.get(1) ?: return@mapNotNull null
            source(url, title)
        }
    }

    private val HIT = Regex("^\\d{1,2}\\. (.*)$")
    private val HIT_URL = Regex("^ {3}(https?://\\S+)$")
}

private fun args(call: Part.ToolCall): JsonObject? = runCatching { Json.parseToJsonElement(call.argumentsJson) as? JsonObject }.getOrNull()

private fun str(o: JsonObject, name: String): String? = (o[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
