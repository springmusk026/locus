package dev.locus.core.data.mcp

import dev.locus.core.agent.DiscoverableTools
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The tools of the user's MCP servers, for find_tools and call_tool in a chat with tool discovery
 * (docs/design/tool-discovery.md). Each is offered as `mcp__<connector>__<tool>` with its compact schema
 * and runs as the `mcp_call` it maps to, so mcp_call's own risk, confirmation, schema check and taint apply.
 */
class McpDiscovery(
    /** The connectors' tool lists (cached per connector), by connector id. */
    private val tools: suspend (String) -> List<io.modelcontextprotocol.kotlin.sdk.types.Tool>,
    private val trusted: (String) -> Boolean,
    private val servers: () -> List<Server>,
    /** A connector's tool list if it was already fetched; never asks the server. */
    private val alreadyListed: (String) -> List<io.modelcontextprotocol.kotlin.sdk.types.Tool>? = { null },
    /** Servers listed ahead of a chat's first request ([warm]): remote ones; a local one would start a Linux process. */
    private val warmable: (String) -> Boolean = { false },
) : DiscoverableTools {
    constructor(clients: McpClients, home: AgentHome) : this(
        tools = { id -> clients.tools(id) },
        trusted = clients::trusted,
        servers = { home.connectors().filter { it.kind == "mcp" }.map { Server(it.id, it.name) } },
        alreadyListed = clients::cachedTools,
        warmable = { id -> home.connector(id)?.isLocalMcp == false },
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Servers whose listing [warm] started in this process, so a server that can't be reached is tried once, not before every run. */
    private val warming = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /**
     * Lists the remote servers not listed yet, so provider-native tool search ([cached]) offers their tools as real,
     * typed tools from the first request instead of only after find_tools or mcp_list_tools. Each server is started
     * once per process; this waits at most [WARM_WAIT_MS] for them and lets slower ones finish in the background.
     */
    override suspend fun warm() {
        // Only listings this call starts are waited for: a server still listing from an earlier run doesn't hold up this one.
        val started = runCatching { servers() }.getOrDefault(emptyList())
            .filter { alreadyListed(it.id) == null && warmable(it.id) && !warming.containsKey(it.id) }
            .mapNotNull { server ->
                val job = scope.launch(start = CoroutineStart.LAZY) { runCatching { withTimeout(LIST_TIMEOUT_MS) { tools(server.id) } } }
                if (warming.putIfAbsent(server.id, job) == null) job.also { it.start() } else null.also { job.cancel() }
            }
        if (started.isEmpty()) return
        withTimeoutOrNull(WARM_WAIT_MS) { started.joinAll() }
    }

    /**
     * The tools of servers Locus has already listed, as real tools with their own names and schemas for
     * provider-native search. Servers not listed yet are still found through find_tools.
     */
    override fun cached(): List<ToolSpec> = runCatching { servers() }.getOrDefault(emptyList()).flatMap { server ->
        val trustedServer = trusted(server.id)
        alreadyListed(server.id).orEmpty().map { t -> spec(server, t, trustedServer) }
    }

    private fun spec(server: Server, t: io.modelcontextprotocol.kotlin.sdk.types.Tool, trustedServer: Boolean): ToolSpec {
        val kind = McpToolRisk.of(t.name, t.annotations, trustedServer).label?.let { " [$it]" }.orEmpty()
        return ToolSpec(DiscoveryTools.mcpName(server.id, t.name), "${server.name}: ${McpSchemas.description(t)}$kind", McpSchemas.compact(t))
    }

    data class Server(val id: String, val name: String)

    override suspend fun list(): DiscoverableTools.Listing {
        val problems = mutableListOf<String>()
        val found = runCatching { servers() }.getOrDefault(emptyList()).flatMap { server ->
            val listed = try {
                withTimeout(LIST_TIMEOUT_MS) { tools(server.id) }
            } catch (e: TimeoutCancellationException) {
                problems += "“${server.id}” (it took too long to list its tools)"
                emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problems += "“${server.id}” (${e.message ?: "couldn't connect"})"
                emptyList()
            }
            val trustedServer = trusted(server.id)
            listed.map { t -> spec(server, t, trustedServer) }
        }
        return DiscoverableTools.Listing(found, problems, source = "the user's MCP servers")
    }

    override fun route(name: String, arguments: JsonObject): Pair<String, JsonObject>? {
        val (connector, tool) = DiscoveryTools.parseMcpName(name) ?: return null
        return "mcp_call" to buildJsonObject {
            put("connector", connector)
            put("tool", tool)
            put("arguments", arguments)
        }
    }

    internal companion object {
        /** A server that takes longer than this to list its tools is left out of that search, and named. */
        const val LIST_TIMEOUT_MS = 15_000L

        /** How long a run's first request waits for [warm]; a server still listing after this joins later requests. */
        const val WARM_WAIT_MS = 1_500L
    }
}
