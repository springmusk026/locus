package dev.locus.core.data.mcp

import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** find_tools waits a while for a slow server's tool list, but never cancels the listing: it still reaches the cache. */
class McpDiscoveryWaitTest {
    @Test
    fun `a listing that outlasts the wait goes on, once per server, and later searches get it`() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val started = AtomicInteger()
        val discovery = McpDiscovery(
            tools = { started.incrementAndGet(); gate.await(); listOf(Tool(name = "search", inputSchema = ToolSchema())).also { finished.complete(Unit) } },
            trusted = { false },
            servers = { listOf(McpDiscovery.Server("slow", "Slow")) },
            listTimeoutMs = 50,
        )
        val first = discovery.list()
        assertTrue(first.problems.single().contains("took too long"), first.problems.toString())
        // A second search while it still lists doesn't start another listing.
        discovery.list()
        assertEquals(1, started.get())
        gate.complete(Unit)
        withTimeout(10_000) { finished.await() }
        val later = discovery.list()
        assertEquals(listOf("mcp__slow__search"), later.tools.map { it.name })
    }
}
