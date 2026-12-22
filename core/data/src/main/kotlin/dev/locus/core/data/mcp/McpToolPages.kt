package dev.locus.core.data.mcp

import dev.locus.core.agent.auth.ServerReason
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool
import kotlin.coroutines.cancellation.CancellationException

/**
 * How one reading of a server's tools/list ended (docs/design/mcp-connectors.md, "Tool lists in pages").
 * Only [Complete] says a tool missing from the list isn't offered: after [Partial] it may be on a page Locus didn't read.
 */
sealed interface McpListing {
    /** Every page was read, up to the one without a `nextCursor`. */
    data object Complete : McpListing

    /** Locus stopped before the end of the list, for [why], having read [read] tools in this listing. */
    data class Partial(
        val why: Why,
        val read: Int,
        /** For [Why.PAGE_FAILED]: what went wrong, scrubbed of secrets and hidden characters, at most [ServerReason.MAX] characters. */
        val error: String? = null,
    ) : McpListing

    enum class Why {
        /** [McpToolPages.MAX_PAGES] pages read and the server had more. */
        PAGE_CAP,

        /** [McpToolPages.MAX_TOOLS] tools read and the server had more. */
        TOOL_CAP,

        /** The server sent a cursor Locus had already sent in this listing: reading on would go round in circles. */
        REPEATED_CURSOR,

        /** A page after the first failed; the pages before it were kept. */
        PAGE_FAILED,
    }
}

/** A server's tools as Locus listed them, page by page, and how the listing ended. */
data class McpToolList(val pages: List<List<McpTool>>, val outcome: McpListing) {
    val tools: List<McpTool> = pages.flatten()
}

/**
 * Reads a server's whole tool list, following `nextCursor` (MCP pagination,
 * https://modelcontextprotocol.io/specification/2026-07-28/server/utilities/pagination). A cursor is opaque:
 * only whether it is null matters (an empty string is a cursor, not the end), and cursors are compared only to
 * stop a server that sends one again.
 */
object McpToolPages {
    /** At most 50 pages: a round trip each, and past that a server is more likely going round than listing. */
    const val MAX_PAGES = 50

    /** At most 1,000 tools: more than a model can choose among, and each one is hashed, pinned and kept in memory. */
    const val MAX_TOOLS = 1_000

    /** The pages read so far. [read] empties it first, so a retry from the first page doesn't add to an earlier try. */
    class Progress {
        @Volatile var pages: List<List<McpTool>> = emptyList()

        /** The error the last page request threw; only that error, as such or as a cause, counts as a page failure. */
        @Volatile var failure: Throwable? = null
        val count: Int get() = pages.sumOf { it.size }
    }

    /** The tools/list request for [cursor]: none for the first page, so that request is what it always was. */
    fun request(cursor: String?): ListToolsRequest = if (cursor == null) ListToolsRequest() else ListToolsRequest(PaginatedRequestParams(cursor = cursor))

    /**
     * Reads pages with [page] (given the cursor, null for the first) into [progress] until one has no `nextCursor`
     * or a limit is reached. A page's error is thrown as it is, so the caller's retries see it; the pages before it
     * stay in [progress].
     */
    suspend fun read(progress: Progress, page: suspend (cursor: String?) -> ListToolsResult): McpListing {
        progress.pages = emptyList()
        val sent = mutableSetOf<String>()
        var cursor: String? = null
        while (true) {
            val result = runCatching { page(cursor) }.onFailure { progress.failure = it }.getOrThrow()
            val room = MAX_TOOLS - progress.count
            progress.pages = progress.pages + listOf(result.tools.take(room))
            val next = result.nextCursor
            val why = when {
                result.tools.size > room -> McpListing.Why.TOOL_CAP
                next == null -> return McpListing.Complete
                progress.count >= MAX_TOOLS -> McpListing.Why.TOOL_CAP
                progress.pages.size >= MAX_PAGES -> McpListing.Why.PAGE_CAP
                !sent.add(next) -> McpListing.Why.REPEATED_CURSOR
                else -> null
            }
            if (why != null) return McpListing.Partial(why, progress.count)
            cursor = next
        }
    }

    /**
     * The list to keep after [e] stopped a listing that had read [progress]'s pages, or null when [e] must be thrown:
     * the first page failed (nothing was read), the listing was cancelled, or [e] isn't the page's own error. [earlier], this run's last listing of
     * the server, gives the tools of the pages not reached; a tool read now replaces its earlier definition.
     */
    fun afterFailure(e: Throwable, progress: Progress, earlier: McpToolList?, scrub: (String) -> String): McpToolList? {
        val read = progress.pages
        // Locus's own errors after a retry (an expired sign-in, a failed connect, a server that crashed again) aren't a
        // page the server failed to send: they fail the listing as before.
        val pageFailed = e is Exception && e !is CancellationException && generateSequence<Throwable>(e) { it.cause }.any { it === progress.failure }
        if (!pageFailed || read.isEmpty()) return null
        val reason = ServerReason.clean(scrub(e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName.orEmpty()))
        return McpToolList(keep(read, earlier), McpListing.Partial(McpListing.Why.PAGE_FAILED, read.sumOf { it.size }, reason))
    }

    /**
     * [read], then [earlier]'s pages past them without the names read now, within [MAX_TOOLS]. Pages keep their
     * places (an emptied one stays), so the next failure lines them up again.
     */
    private fun keep(read: List<List<McpTool>>, earlier: McpToolList?): List<List<McpTool>> {
        val names = read.flatten().mapTo(HashSet()) { it.name }
        var room = MAX_TOOLS - read.sumOf { it.size }
        val rest = earlier?.pages.orEmpty().drop(read.size).map { p ->
            p.filter { it.name !in names }.take(room.coerceAtLeast(0)).also { room -= it.size }
        }
        return read + rest
    }

    /** The line mcp_list_tools adds for a list that stopped early; the server's own words are marked ([McpErrors]). */
    fun noteForModel(p: McpListing.Partial, server: String): String = when (p.why) {
        McpListing.Why.PAGE_CAP, McpListing.Why.TOOL_CAP ->
            "Locus read only the first ${count(p.read)} tools “$server” lists (it reads at most ${count(MAX_TOOLS)} tools in $MAX_PAGES pages), so its other tools aren't here and can't be called."
        McpListing.Why.REPEATED_CURSOR ->
            "“$server” sent the same page of its tool list again, so Locus stopped reading after ${count(p.read)} tools: some of its tools may be missing."
        McpListing.Why.PAGE_FAILED ->
            "A later page of “$server”'s tool list failed, so some of its tools may be missing. The error:\n" + McpErrors.server(p.error.orEmpty(), server)
    }

    private fun count(n: Int) = "%,d".format(java.util.Locale.ROOT, n)
}
