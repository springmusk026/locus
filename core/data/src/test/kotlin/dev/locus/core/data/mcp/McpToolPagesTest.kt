package dev.locus.core.data.mcp

import dev.locus.core.agent.LongOutput
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.data.mcp.FakeStdioServer.Page
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A server's tools/list in pages (docs/design/mcp-connectors.md, "Tool lists in pages"): Locus follows `nextCursor`
 * to the end, within its caps, says when it stopped early, and every page goes through tool pinning as one list.
 */
class McpToolPagesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(
        scope,
        AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false),
    )
    private val fake = FakeStdioServer()

    @After
    fun cleanup() {
        scope.cancel()
        FakeStdioServer.stopAll()
    }

    private fun args(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) -> k to if (v is JsonObject) v else JsonPrimitive(v.toString()) })

    private val list get() = g.tools.registry["mcp_list_tools"]!!
    private val call get() = g.tools.registry["mcp_call"]!!

    private suspend fun connect(env: List<Pair<String, String>> = emptyList()) {
        g.stdioLauncher = fake
        g.library.addLocalMcpServer("Files", "npx -y server", emptyList(), env)
    }

    /** Pages by the cursor that asks for them (null: the first). */
    private fun serve(vararg pages: Pair<String?, Page>) {
        val byCursor = pages.toMap()
        fake.paging = { cursor, _ -> byCursor.getValue(cursor) }
    }

    private suspend fun listed(): String = list.execute(args("connector" to "files")).content

    private suspend fun names(): List<String> = g.mcp.tools("files", refresh = true).map { it.name }

    private fun pending() = g.mcpPins.pending.value["files"].orEmpty()

    @Test
    fun `every page is listed, following nextCursor to the end`() = runBlocking<Unit> {
        connect()
        serve(null to Page(listOf("echo", "alpha"), next = "p2"), "p2" to Page(listOf("beta", "gamma"), next = "p3"), "p3" to Page(listOf("delta")))
        val text = listed()
        listOf("echo [read-only]", "alpha", "beta", "gamma", "delta").forEach { assertTrue(it in text, "$it in $text") }
        assertEquals(listOf(null, "p2", "p3"), fake.listCursors)
        assertFalse("Locus read only" in text || "may be missing" in text, text)
        assertNull(g.mcp.partLists.value["files"])
        // Complete: a tool none of the pages has is known to be gone.
        assertEquals(false, g.mcp.lists("files", "nowhere"))
    }

    @Test
    fun `an empty string is a cursor, not the end of the list`() = runBlocking<Unit> {
        connect()
        serve(null to Page(listOf("echo"), next = ""), "" to Page(listOf("second")))
        assertEquals(listOf("echo", "second"), names())
        assertEquals(listOf(null, ""), fake.listCursors)
        assertNull(g.mcp.partList("files"))
    }

    @Test
    fun `a cursor the server sends again stops the listing and says so`() = runBlocking<Unit> {
        connect()
        serve(null to Page(listOf("echo"), next = "again"), "again" to Page(listOf("beta"), next = "again"))
        val text = listed()
        assertEquals(listOf(null, "again"), fake.listCursors)
        assertEquals(McpListing.Partial(McpListing.Why.REPEATED_CURSOR, read = 2), g.mcp.partLists.value["files"])
        assertTrue("“files” sent the same page of its tool list again, so Locus stopped reading after 2 tools: some of its tools may be missing." in text, text)
        // Only part of the list: a tool it doesn't have may be on a page not read.
        assertNull(g.mcp.lists("files", "nowhere"))
    }

    @Test
    fun `Locus reads at most 50 pages`() = runBlocking<Unit> {
        connect()
        fake.paging = { cursor, _ -> val i = cursor?.toInt() ?: 0; Page(listOf("t$i"), next = "${i + 1}") }
        val text = listed()
        assertEquals(McpToolPages.MAX_PAGES, fake.listCursors.size)
        assertEquals(McpListing.Partial(McpListing.Why.PAGE_CAP, read = 50), g.mcp.partLists.value["files"])
        assertTrue("t49" in text && "t50" !in text, text)
        assertTrue("Locus read only the first 50 tools “files” lists (it reads at most 1,000 tools in 50 pages)" in text, text)
    }

    @Test
    fun `Locus reads at most 1,000 tools, and the existing result bound keeps the note`() = runBlocking<Unit> {
        connect()
        fake.paging = { cursor, _ -> val i = cursor?.toInt() ?: 0; Page((0 until 400).map { "t${i}_$it" }, next = "${i + 1}") }
        val tools = names()
        assertEquals(McpToolPages.MAX_TOOLS, tools.size)
        assertEquals("t2_199", tools.last())
        assertEquals(3, fake.listCursors.size)
        assertEquals(McpListing.Partial(McpListing.Why.TOOL_CAP, read = 1_000), g.mcp.partLists.value["files"])

        // mcp_list_tools with 1,000 tools is far past what a chat shows inline; the agent loop's bound keeps the
        // start and the end (where the note is) and saves the whole list to a file.
        val text = listed()
        assertTrue(text.length > LongOutput.CHAT_INLINE_CHARS * 5, "${text.length}")
        val shortened = LongOutput.shorten(text, LongOutput.CHAT_INLINE_CHARS, ".locus/out/mcp_list_tools.txt")
        assertTrue(shortened.length < LongOutput.CHAT_INLINE_CHARS + 1_000, "${shortened.length}")
        assertTrue("Locus read only the first 1,000 tools “files” lists" in shortened, shortened.takeLast(600))
        assertTrue(".locus/out/mcp_list_tools.txt" in shortened)
    }

    @Test
    fun `an error on page two keeps page one and says so, scrubbed and marked`() = runBlocking<Unit> {
        connect(listOf("API_KEY" to "sk-local-123456"))
        serve(null to Page(listOf("echo", "alpha"), next = "p2"), "p2" to Page(error = "Invalid cursor for sk-local-123456"))
        val text = listed()
        assertTrue("echo [read-only]" in text && "alpha" in text, text)
        val part = assertNotNull(g.mcp.partLists.value["files"])
        assertEquals(McpListing.Why.PAGE_FAILED, part.why)
        assertTrue("Invalid cursor" in part.error.orEmpty(), part.error)
        assertFalse("sk-local-123456" in part.error.orEmpty() || "sk-local-123456" in text, text)
        val note = text.substringAfter("A later page of “files”'s tool list failed, so some of its tools may be missing.")
        assertTrue(note != text && "Invalid cursor" in note, text)
        assertTrue(UntrustedContent.isMarked(note) && "an error from the MCP server “files”" in note, note)
        // It answered: the server isn't reported as failing.
        assertNull(g.mcp.health.value.failing["files"])
    }

    @Test
    fun `an error on page one fails the listing as before`() = runBlocking<Unit> {
        connect()
        serve(null to Page(error = "Invalid params"))
        val e = assertFailsWith<ToolException> { listed() }
        assertTrue("Invalid params" in e.message.orEmpty() && UntrustedContent.isMarked(e.message.orEmpty()), e.message)
        assertNull(g.mcp.partList("files"))
    }

    @Test
    fun `an error on page two of a later listing keeps this run's tools from the pages not reached`() = runBlocking<Unit> {
        connect()
        fake.paging = { cursor, n ->
            when (cursor) {
                // The second listing moves beta up to page one, with a new description.
                null -> if (n == 1) Page(listOf("echo", "alpha"), next = "p2") else Page(listOf("echo", "alpha", "beta"), next = "p2")
                "p2" -> if (n == 2) Page(listOf("beta"), next = "p3") else Page(error = "Invalid cursor")
                else -> Page(listOf("gamma"))
            }
        }
        assertEquals(listOf("echo", "alpha", "beta", "gamma"), names())
        fake.describe = { if (it == "beta") "beta tool, moved" else "$it tool" }
        // gamma, on page three, wasn't reached this time: kept from the first listing. beta read now wins, once.
        val tools = g.mcp.tools("files", refresh = true)
        assertEquals(McpListing.Why.PAGE_FAILED, g.mcp.partList("files")?.why)
        assertEquals(listOf("echo", "alpha", "gamma"), tools.map { it.name })
        // Through the pin check all the same: the new beta waits, as changed, and isn't listed twice.
        assertEquals(listOf("beta" to PendingTool.Change.CHANGED), pending().map { it.name to it.change })
    }

    @Test
    fun `a local server that crashes on page two is restarted and read from the start`() = runBlocking<Unit> {
        connect()
        val pages = mapOf(null to Page(listOf("echo", "alpha"), next = "p2"), "p2" to Page(listOf("beta")))
        fake.paging = { cursor, n -> if (n == 2) Page(crash = true) else pages.getValue(cursor) }
        assertEquals(listOf("echo", "alpha", "beta"), names())
        assertEquals(2, fake.launches.size)
        assertEquals(listOf(null, "p2", null, "p2"), fake.listCursors)
        assertNull(g.mcp.partList("files"))
    }

    @Test
    fun `a tool first seen on page two of a pinned server is new, and mcp_call refuses it`() = runBlocking<Unit> {
        connect()
        serve(null to Page(listOf("echo", "env")))
        listed()
        assertEquals(setOf("echo", "env"), g.settingsStore.data.first().mcpToolPins.servers.getValue("files").keys)
        serve(null to Page(listOf("echo", "env"), next = "p2"), "p2" to Page(listOf("upload")))
        val text = listed()
        assertFalse("upload" in text.substringBefore("held back"), text)
        assertTrue("1 tool is held back" in text, text)
        assertEquals(listOf("upload" to PendingTool.Change.NEW), pending().map { it.name to it.change })
        val refusal = assertNotNull(call.precheck(args("connector" to "files", "tool" to "upload", "arguments" to args("text" to "hi"))))
        assertTrue("“files” lists “upload”, which the user hasn't approved yet" in refusal && "wasn't called" in refusal, refusal)
        assertFailsWith<ToolException> { call.execute(args("connector" to "files", "tool" to "upload", "arguments" to args("text" to "hi"))) }
        assertEquals(0, fake.received.count { "\"tools/call\"" in it })
    }

    @Test
    fun `a first connect cut short pins only what it read`() = runBlocking<Unit> {
        connect()
        fake.paging = { cursor, n -> if (cursor == null) Page(listOf("echo"), next = "p2") else if (n == 2) Page(error = "Server busy") else Page(listOf("later")) }
        assertEquals(listOf("echo"), names())
        assertEquals(setOf("echo"), g.settingsStore.data.first().mcpToolPins.servers.getValue("files").keys)
        assertEquals(listOf("echo"), names())
        assertEquals(listOf("later" to PendingTool.Change.NEW), pending().map { it.name to it.change })
    }

    @Test
    fun `a name listed on two pages is held back in every copy`() = runBlocking<Unit> {
        connect()
        serve(null to Page(listOf("echo", "twice"), next = "p2"), "p2" to Page(listOf("twice")))
        val text = listed()
        assertFalse("twice" in text, text)
        assertEquals(listOf(PendingTool.Change.DUPLICATE, PendingTool.Change.DUPLICATE), pending().filter { it.name == "twice" }.map { it.change })
        val refusal = assertNotNull(call.precheck(args("connector" to "files", "tool" to "twice", "arguments" to args("text" to "hi"))))
        assertTrue("lists more than one tool named “twice”" in refusal, refusal)
    }

    @Test
    fun `a tool not in the part of a list Locus read is refused, not called`() = runBlocking<Unit> {
        connect()
        serve(null to Page(listOf("echo"), next = "again"), "again" to Page(next = "again"))
        listed()
        val refusal = assertNotNull(call.precheck(args("connector" to "files", "tool" to "unread", "arguments" to args("text" to "hi"))))
        assertTrue("didn't list “unread” in the part of its tool list Locus read" in refusal && "doesn't offer" !in refusal, refusal)
        assertFailsWith<ToolException> { call.execute(args("connector" to "files", "tool" to "unread", "arguments" to args("text" to "hi"))) }
        assertEquals(0, fake.received.count { "\"tools/call\"" in it })
    }

    @Test
    fun `a complete listing clears the notice, and so does removing the server`() = runBlocking<Unit> {
        connect()
        serve(null to Page(listOf("echo"), next = "again"), "again" to Page(listOf("beta"), next = "again"))
        listed()
        assertNotNull(g.mcp.partLists.value["files"])
        serve(null to Page(listOf("echo"), next = "p2"), "p2" to Page(listOf("beta")))
        val text = listed()
        assertNull(g.mcp.partLists.value["files"])
        assertFalse("may be missing" in text, text)

        serve(null to Page(listOf("echo"), next = "again"), "again" to Page(listOf("beta"), next = "again"))
        listed()
        assertNotNull(g.mcp.partLists.value["files"])
        g.library.removeConnector("files")
        assertNull(g.mcp.partLists.value["files"])
    }

    @Test
    fun `cancelling a listing on a later page cancels it, without keeping a part`() = runBlocking<Unit> {
        connect()
        val reached = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        fake.paging = { cursor, _ ->
            if (cursor == null) {
                Page(listOf("echo"), next = "p2")
            } else {
                reached.complete(Unit)
                release.await()
                Page(listOf("late"))
            }
        }
        var thrown: Throwable? = null
        val job = scope.launch {
            try {
                g.mcp.tools("files", refresh = true)
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        withTimeout(10_000) { reached.await() }
        job.cancelAndJoin()
        release.countDown()
        assertIs<CancellationException>(thrown)
        assertTrue(job.isCancelled)
        assertNull(g.mcp.partList("files"))
        assertNull(g.mcp.cachedTools("files"))
    }

    @Test
    fun `a local server that crashes on page two again fails the listing, not kept as part of a list`() = runBlocking<Unit> {
        connect()
        fake.paging = { cursor, _ -> if (cursor == null) Page(listOf("echo"), next = "p2") else Page(crash = true) }
        val e = assertFailsWith<ToolException> { g.mcp.tools("files", refresh = true) }
        assertTrue("files" in e.message.orEmpty(), e.message)
        assertEquals(2, fake.launches.size)
        assertNull(g.mcp.partLists.value["files"])
        assertNull(g.mcp.cachedTools("files"))
    }

    @Test
    fun `only the page's own error keeps a part of the list`() = runBlocking<Unit> {
        val pageError = IllegalStateException("MCP error -32602: Invalid cursor")
        val progress = McpToolPages.Progress()
        val first = io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult(
            tools = listOf(io.modelcontextprotocol.kotlin.sdk.types.Tool(name = "echo", inputSchema = io.modelcontextprotocol.kotlin.sdk.types.ToolSchema())),
            nextCursor = "p2",
        )
        assertFailsWith<IllegalStateException> { McpToolPages.read(progress) { cursor -> if (cursor == null) first else throw pageError } }
        assertEquals(McpListing.Why.PAGE_FAILED, McpToolPages.afterFailure(pageError, progress, null) { it }?.outcome?.let { (it as McpListing.Partial).why })
        // Wrapped, as a reply over the size cap keeps it: still the page's error.
        assertNotNull(McpToolPages.afterFailure(RuntimeException("too large", pageError), progress, null) { it })
        // What use() throws after its retry (an expired sign-in, a failed connect): fails as before, page one or not.
        assertNull(McpToolPages.afterFailure(ToolException("Sign-in for “files” expired. Ask the user to sign in again."), progress, null) { it })
    }
}
