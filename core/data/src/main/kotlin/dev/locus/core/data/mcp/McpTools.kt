package dev.locus.core.data.mcp

import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.JsonSchemas
import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.ReviewerClearance
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.ConnectorKeys
import dev.locus.core.agent.home.KeyOrigins
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.mcp.McpAuthException
import dev.locus.core.agent.mcp.McpOAuth
import dev.locus.core.agent.str
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolReach
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import dev.locus.core.model.runCatchingCancellable
import io.ktor.client.request.header
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** One MCP client per connector, connected on first use and reused. */
@Singleton
class McpClients @Inject constructor(
    private val home: AgentHome,
    private val secrets: SecretResolver,
    private val signIn: McpSignIn,
    /** Local (stdio) servers, run in Linux; the same two tools reach them. */
    val local: LocalMcpServers,
    /** The app's shared OkHttpClient: its connection pool is the one dropped after a network switch. */
    okHttp: okhttp3.OkHttpClient,
    /** Which address each key was saved for; a key goes nowhere else. */
    val origins: KeyOrigins,
    /** The tool definitions the user approved; a changed or new tool waits for approval (docs/design/mcp-connectors.md, "Tool pinning"). */
    val pins: McpToolPinStore,
    /** The pictures, files and links servers return, checked and kept (docs/design/mcp-connectors.md, "Pictures in replies", "Files and links in replies"). */
    val pictures: McpPictures = McpPictures(PictureDecoder.NONE, null),
) {
    // A Ktor client of its own over the app's OkHttpClient, following redirects only within the server's origin.
    private val http by lazy { mcpHttpClient(okHttp, replyCap) }

    /** The most one reply (or one event) may be ([ReplyCap]); tests lower it before the first connection. */
    internal var replyCap: Long = McpReplyCaps.MAX_BYTES
    /** A connector's open connection, with the OAuth access token it was built with, to notice refreshes. */
    private class Connection(val client: Client, val token: String?)

    private val connections = ConcurrentHashMap<String, Connection>()

    /** By connector: one at a time signs in, connects or closes it. A server that doesn't answer holds up no other. */
    private val locks = ConcurrentHashMap<String, Mutex>()
    /** Each connector's last tool list as the server sent it, so approvals don't ask the server again on every call. */
    private val toolLists = ConcurrentHashMap<String, McpToolList>()

    /** The keys and tokens each remote server was connected with since Locus started, in every form ([ConnectorKeys.wireForms]). */
    private val sentKeys = ConcurrentHashMap<String, Set<String>>()

    private val _partLists = MutableStateFlow<Map<String, McpListing.Partial>>(emptyMap())

    /**
     * Servers whose last listing in this run stopped before the end of their tool list, and why ([McpToolPages]).
     * A complete listing, or forgetting the connector, clears it. Shown on the server in Library → Connectors.
     */
    val partLists: StateFlow<Map<String, McpListing.Partial>> = _partLists

    private val _health = MutableStateFlow(RemoteMcpHealth())

    /**
     * What Locus last saw of each remote server in this run: whether connecting and listing tools
     * worked. Used to pick, when a chat is created, whether to rely on a vendor's server (see
     * [McpPreference]). Local servers report through [LocalMcpServers.health] instead.
     */
    val health: StateFlow<RemoteMcpHealth> = _health

    /** The secret values [id] was started or connected with: what its replies, files and errors are held to. */
    fun secretsOf(id: String): Set<String> = local.secretsOf(id) + sentKeys[id].orEmpty()

    /** [text] about or from [id] without the running local servers' secrets, or the key [id] itself was sent. */
    fun scrub(id: String, text: String): String = McpSecrets(sentKeys[id].orEmpty(), emptySet()).scrub(local.scrub(text))

    private fun noteHealth(id: String, failure: Throwable?) {
        if (failure is kotlinx.coroutines.CancellationException) return
        _health.update { h ->
            if (failure == null) h.copy(working = h.working + id, failing = h.failing - id)
            else h.copy(working = h.working - id, failing = h.failing + (id to (failure.message?.let { scrub(id, it) } ?: "Couldn't connect.")))
        }
    }

    /**
     * Runs [block] with the connector's client. For OAuth connectors a failure is retried once on a
     * fresh connection with a refreshed token, since a cached connection keeps its old token.
     * A local server is started on demand; [idempotent] calls (listing tools) are retried once on a
     * fresh process if it crashes mid-call.
     */
    suspend fun <T> use(id: String, idempotent: Boolean = false, block: suspend (Client) -> T): T {
        home.connector(id)?.takeIf { it.isLocalMcp }?.let { return local.use(it, idempotent, block) }
        // A server that can't be reached or refuses its credentials counts as failing until it answers again.
        val (connector, client) = runCatching { client(id) }.onFailure { noteHealth(id, it) }.getOrThrow()
        return try {
            capped(id) { block(client) }
        } catch (e: Exception) {
            // Only an HTTP 401, and only for calls that just read: retrying after any other error, or a
            // write after any error at all, could run it twice. A write drops the connection so the next
            // call signs in afresh, and the agent decides whether to call again.
            if (!idempotent && connector.auth.type == "oauth" && isAuthFailure(e)) {
                startOver(id)
                throw ToolException("“$id” refused the sign-in, so Locus renewed it. The call may not have run: check before calling it again.")
            }
            if (e is kotlinx.coroutines.CancellationException || connector.auth.type != "oauth" || !isAuthFailure(e)) throw e
            startOver(id)
            renewed(connector) { signIn.forceRefresh(connector.auth.secret, connector.baseUrl) } ?: throw signInExpired(id)
            // The retry's reply is capped the same way.
            capped(id) { block(client(id).second) }
        }
    }

    /**
     * [block]'s value. A reply over the cap ([McpReplyCaps.hit]), or memory running out while it was read or parsed,
     * becomes Locus's own message, and the connection goes, so the next call opens a fresh one.
     */
    private suspend fun <T> capped(id: String, block: suspend () -> T): T = try {
        block()
    } catch (e: OutOfMemoryError) {
        throw tooLarge(id, e)
    } catch (e: Exception) {
        // Whatever the transport wrapped it in.
        throw if (McpReplyCaps.hit(e)) tooLarge(id, e) else e
    }

    private suspend fun tooLarge(id: String, cause: Throwable): ToolException {
        lockOf(id).withLock { disconnect(id) }
        return ToolException(McpReplyCaps.message(displayName(id))).apply { initCause(cause) }
    }

    suspend fun client(id: String): Pair<Connector, Client> = lockOf(id).withLock {
        val connector = home.connector(id)?.takeIf { it.kind == "mcp" && it.local == null } ?: throw ToolException("No active MCP connector “$id”.")
        // Refreshes a token that's about to expire; a new token means a new connection.
        val token = if (connector.auth.type == "oauth") oauthToken(connector) else null
        connections[id]?.let { cached ->
            if (token == null || cached.token == token) return@withLock connector to cached.client
            disconnect(id)
        }
        val made = open(connector, token)
        connections[id] = made
        connector to made.client
    }

    private fun lockOf(id: String): Mutex = locks.getOrPut(id) { Mutex() }

    /** Closes [id]'s connection, if there is one. Under its lock. */
    private suspend fun disconnect(id: String) {
        connections.remove(id)?.let { runCatching { it.client.close() } }
    }

    /** A connection to [connector] with [token]. An OAuth token the server no longer accepts is refreshed once, and the connection tried again. */
    private suspend fun open(connector: Connector, token: String?): Connection {
        var used = token
        val client = attempt { connect(connector, token) }.recoverCatching { e ->
            used = (if (connector.auth.type == "oauth") refreshedAfter(connector, e) else null) ?: throw couldNotConnect(connector, e)
            attempt { connect(connector, used) }.getOrElse { throw couldNotConnect(connector, it) }
        }
        return Connection(client.getOrThrow(), used)
    }

    /** [block]'s value or failure; a caller stopped meanwhile is stopped, which says nothing about the server. */
    private suspend fun <T> attempt(block: suspend () -> T): Result<T> =
        runCatching { block() }.onFailure { currentCoroutineContext().ensureActive() }

    /** A new token after connecting failed with [why]; null when there's none, and then [why] is what's told. */
    private suspend fun refreshedAfter(connector: Connector, why: Throwable): String? =
        attempt { signIn.forceRefresh(connector.auth.secret, connector.baseUrl) }.getOrElse { e ->
            if (isAuthFailure(why) && e is McpAuthException && e.expired) throw signInExpired(connector.id)
            null
        }

    private fun couldNotConnect(connector: Connector, e: Throwable) =
        ToolException("Could not connect to ${connector.host}: " + McpErrors.server(scrub(connector.id, e.message.orEmpty()), connector.id))

    /**
     * Whether the server refused the request with HTTP 401, as the transport reports it. Never judged from
     * message text: a server (or a tool's own error) can put "401" in any message after doing the work.
     */
    internal fun isAuthFailure(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.any { it is StreamableHttpError && it.code == 401 }

    private suspend fun oauthToken(connector: Connector): String {
        renewed(connector) { signIn.accessToken(connector.auth.secret, connector.baseUrl) }?.let { return it }
        // A session issued for another server (RFC 8707 resource) is never sent here.
        val resource = signIn.sessionResource(connector.auth.secret)
        if (resource != null && !McpOAuth.covers(resource, connector.baseUrl)) {
            throw ToolException("“${connector.id}”'s saved sign-in is for $resource, not ${connector.host}, so Locus didn't send it. Ask the user to sign in again under Library → Connectors.")
        }
        throw ToolException("“${connector.id}” needs the user to sign in. Ask them to tap Sign in under Library → Connectors.")
    }

    /** [token]'s answer; a refresh that failed says whether the user has to sign in again or it's worth trying later. */
    private suspend fun renewed(connector: Connector, token: suspend () -> String?): String? = attempt(token).getOrElse { e ->
        if (e is McpAuthException && e.expired) throw signInExpired(connector.id)
        throw ToolException(
            "Locus couldn't renew the sign-in for “${connector.id}” just now, so nothing was sent. The user is still signed in: " +
                "try again later, when the phone is online and the server answers. " + McpErrors.server(e.message ?: e::class.simpleName.orEmpty(), connector.id),
        )
    }

    private fun signInExpired(id: String) = ToolException("Sign-in for “$id” expired. Ask the user to sign in again under Library → Connectors.")

    private suspend fun connect(connector: Connector, oauthToken: String?): Client {
        val secret = when (connector.auth.type) {
            "none" -> null
            "oauth" -> oauthToken
            // Only to the address the key was saved for.
            else -> ConnectorKeys.resolve(connector, secrets, origins)
        }
        if (secret != null) sentKeys.merge(connector.id, ConnectorKeys.wireForms(connector.auth, secret)) { before, now -> before + now }
        val keyHeader = when {
            secret == null -> null
            connector.auth.type == "query" -> KeyInAddress.header(connector.auth.name, secret)
            else -> ConnectorKeys.header(connector.auth, secret)
        }
        return local.protocols.connect(connector, ::isAuthFailure) { mode ->
            val transport = StreamableHttpClientTransport(http, connector.baseUrl) {
                keyHeader?.let { (name, value) -> header(name, value) }
                // By the definitions Locus checked the call against.
                McpParamHeaders.add(this) { toolLists[connector.id]?.tools.orEmpty() }
            }
            mcpClient(mode).also { it.connect(transport) }
        }
    }

    /**
     * The connector's tools this chat may use, fetched once and kept until [forget] or a [refresh]. Only
     * tools whose definition matches what the user approved are returned ([McpToolPinStore]): a changed
     * or new tool is held back until the user approves it, and then only for chats created after that.
     */
    suspend fun tools(id: String, refresh: Boolean = false): List<McpTool> = pins.filter(id, listed(id, refresh))

    /**
     * Everything the server lists, approved or not, every page of it ([McpToolPages]). A page after the first that
     * fails keeps what was read, and this run's earlier tools from the pages not reached. It's caught out here, after
     * [use] retried (a refreshed sign-in, a restarted local server), so those retries still see the error.
     */
    private suspend fun listed(id: String, refresh: Boolean): List<McpTool> = listing(id, refresh).tools

    /** [listed]'s list with how it ended: this run's, or read now when there's none yet (or [refresh]). */
    private suspend fun listing(id: String, refresh: Boolean): McpToolList {
        if (!refresh) toolLists[id]?.let { return it }
        val earlier = toolLists[id]
        val progress = McpToolPages.Progress()
        val list = runCatching { use(id, idempotent = true) { c -> McpToolPages.read(progress) { cursor -> withoutBroken(id, c, c.listTools(McpToolPages.request(cursor), RequestOptions(timeout = McpProgress.CALL_TIMEOUT))) } } }
            .map { McpToolList(progress.pages, it) }
            .recoverCatching { e -> McpToolPages.afterFailure(e, progress, earlier) { scrub(id, it) } ?: throw e }
            .also { noteHealth(id, it.exceptionOrNull()) }
            .getOrThrow()
        toolLists[id] = list
        // From the map, not this listing: a concurrent listing of the same server may have written it since.
        _partLists.update { m -> (toolLists[id]?.outcome as? McpListing.Partial)?.let { m + (id to it) } ?: (m - id) }
        return list
    }

    /** [page] without the tools [c]'s protocol says a client must leave out: their marks for headers are broken ([McpParamHeaders]). */
    private fun withoutBroken(id: String, c: Client, page: ListToolsResult): ListToolsResult =
        if (home.connector(id)?.isLocalMcp == true || !McpProtocols.modern(c)) page else page.copy(tools = page.tools.filter { McpParamHeaders.of(it) != null })

    /** How many of [id]'s listed tools [usable] leaves out: new or changed ones held back, or ones for new chats. */
    fun heldBack(id: String, usable: List<McpTool>): Int = (toolLists[id]?.tools?.size ?: 0) - usable.size

    /**
     * Why [tool] of [id] can't be called in this chat (held back by its pin, or not in the part of a list Locus read,
     * so there's nothing to check it against), or null when it can. A server not listed in this run is listed first,
     * the same way [tools] lists it (a first connect pins what it read, nothing more); a list that can't be read
     * leaves nothing to check against, so that's a refusal too, with why (#834).
     */
    suspend fun refusal(id: String, tool: String): String? {
        val list = toolLists[id] ?: runCatching { listing(id, refresh = false) }.getOrElse { e ->
            if (e is kotlinx.coroutines.CancellationException || e !is Exception) throw e
            return "Locus couldn't read “$id”'s tool list, so it can't check “$tool” against what the user approved. " +
                McpErrors.forModel(e, id) { scrub(id, it) }.message.orEmpty()
        }
        val unread = list.outcome is McpListing.Partial && list.tools.none { it.name == tool }
        return if (unread) {
            "“$id” didn't list “$tool” in the part of its tool list Locus read, so Locus can't check it against what the user approved."
        } else {
            pins.refusal(id, list.tools, tool)
        }
    }

    /** The skills servers provide, and the user's approvals of them. */
    val skills = McpSkills(this, home)

    /** What each connector linked to in each chat, for [McpReadResource]. */
    internal val links = McpResourceLinks()

    /** Whether [id]'s server, on the connection it has now, lets a client read its resources. Asks nothing. */
    internal suspend fun offersResources(id: String): Boolean =
        runCatchingCancellable { use(id) { it.serverCapabilities?.resources != null } }.getOrDefault(false)

    /** How [id]'s last listing in this run stopped early; null when it was complete or there was none. */
    fun partList(id: String): McpListing.Partial? = toolLists[id]?.outcome as? McpListing.Partial

    /** Whether [id] is a connected MCP server (remote or local), as [use] needs it. */
    fun connected(id: String): Boolean = home.connector(id)?.kind == "mcp"

    /** Whether [id]'s last listing has [tool], approved or not; null when Locus can't tell (not listed in this run, or only in part). */
    fun lists(id: String, tool: String): Boolean? =
        toolLists[id]?.let { list -> list.tools.any { it.name == tool }.takeIf { it || list.outcome == McpListing.Complete } }

    /** [id]'s approved tools if Locus has already fetched its list, without asking the server; null otherwise. */
    fun cachedTools(id: String): List<McpTool>? = toolLists[id]?.let { pins.cachedFilter(id, it.tools) }

    /** Lists [id]'s tools afresh to see whether it works now; the outcome lands in [health]. */
    suspend fun check(id: String): Boolean = runCatching { tools(id, refresh = true) }
        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        .isSuccess

    /**
     * Whether [id] is a vendor's own server from the template catalogue ([McpTemplates.official]),
     * so its tool annotations are trusted.
     */
    fun trusted(id: String): Boolean = home.connector(id)?.let { McpTemplates.official(it) != null } ?: false

    fun connector(id: String): Connector? = home.connector(id)

    /** [id]'s name as the user sees it in Library ("Home Assistant"), or the id made readable when it's gone. */
    fun displayName(id: String): String = home.connector(id)?.takeIf { it.name.isNotBlank() }?.shownName ?: McpNames.humanize(id)

    /** [id]'s always-confirm rules when it's a Home Assistant server ([HomeAssistantSafety]); null otherwise. */
    fun homeAssistantRules(id: String): Connector.HomeAssistantRules? =
        home.connector(id)?.takeIf(HomeAssistantSafety::applies)?.let { it.homeAssistant ?: Connector.HomeAssistantRules() }

    /** Drops a cached connection (or stops a local server), e.g. after the connector or its key changed. */
    suspend fun forget(id: String) {
        startOver(id)
        local.stop(id, "Stopped: its settings changed")
        // Another key or account may be behind the same address now: what the user allowed was for the one before.
        pins.forgetCalls(id)
        // Last: whoever shows them asks again at once, on a new connection.
        skills.forget(id)
    }

    /** The next use of [id] connects and lists its tools afresh, which also renews a refused sign-in. Its account is the same, so what the user allowed stays, and what screens show of it. */
    private suspend fun startOver(id: String) {
        toolLists.remove(id)
        _partLists.update { it - id }
        // What we saw of it before no longer says anything.
        _health.update { h -> h.copy(working = h.working - id, failing = h.failing - id, generation = h.generation + 1) }
        lockOf(id).withLock { disconnect(id) }
    }
}

/**
 * Remote MCP servers that answered (listed their tools) and ones whose last attempt failed, with why,
 * since Locus started. [generation] moves when a connector changes, so screens re-read it.
 */
data class RemoteMcpHealth(
    val working: Set<String> = emptySet(),
    val failing: Map<String, String> = emptyMap(),
    val generation: Int = 0,
)

fun mcpTools(clients: McpClients): List<Tool> = listOf(McpListTools(clients), McpCall(clients), McpReadResource(clients))

internal class McpListTools(private val clients: McpClients) : Tool {
    override val risk = ToolRisk.READ

    // Asks the servers for their tools.
    override val reach = ToolReach.INTERNET
    override val spec = ToolSpec(
        "mcp_list_tools",
        "List the tools an MCP connector offers, each with a compact JSON Schema of its arguments. Call before mcp_call. " +
            "Pass `tool` for one tool's full description and schema.",
        ObjectSchema()
            .string("connector", "MCP connector id from <available_connectors>.")
            .string("tool", "One tool's name, for its full description and schema.", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) = args.str("tool")?.let { "Look at ${args.str("connector")} → $it" } ?: "List ${args.str("connector")} tools"

    /** The server's tools; a failure the server caused is marked as its words ([McpErrors]). */
    private suspend fun listed(id: String): List<McpTool> = runCatching { clients.tools(id, refresh = true) }.getOrElse { e ->
        throw if (e is kotlinx.coroutines.CancellationException || e !is Exception) e else McpErrors.forModel(e, id) { clients.scrub(id, it) }
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        val id = args.str("connector").orEmpty()
        val tools = listed(id)
        // Only names and a count: what a held-back tool says is exactly what isn't trusted yet.
        val held = clients.heldBack(id, tools).takeIf { it > 0 }?.let {
            "\n\n$it ${if (it == 1) "tool is" else "tools are"} held back until the user approves them as they are now (new to Locus, or changed since approved). " +
                "The user can review them in Library → Connectors; an approval applies to new chats."
        }.orEmpty() + clients.partList(id)?.let { "\n\n" + McpToolPages.noteForModel(it, id) }.orEmpty()
        // Shown without a key a server repeats in its own words; checks and pins use what it sent.
        fun shown(t: McpTool) = McpSchemas.scrubbed(t) { clients.scrub(id, it) }
        if (tools.isEmpty()) return ToolResult("This server offers no tools you can use." + held)
        val trusted = clients.trusted(id)
        fun kind(t: McpTool) = McpToolRisk.of(t.name, t.annotations, trusted).label?.let { " [$it]" }.orEmpty()
        args.str("tool")?.takeIf { it.isNotBlank() }?.let { name ->
            clients.refusal(id, name)?.let { throw ToolException(it) }
            val t = tools.firstOrNull { it.name == name }?.let(::shown)
                ?: throw ToolException("“$id” has no tool “$name”. Its tools: ${tools.joinToString { it.name }}.")
            return ToolResult(
                UntrustedContent.wrap("${t.name}${kind(t)} — ${t.description.orEmpty().trim()}\narguments: ${t.schemaJson()}", UntrustedContent.note("from the MCP server “$id”")),
            )
        }
        // Tool descriptions are the server's own words, so they're marked like its results.
        return ToolResult(
            UntrustedContent.wrap(
                tools.map(::shown).joinToString("\n\n") { t -> "${t.name}${kind(t)} — ${McpSchemas.description(t)}\narguments: ${McpSchemas.compact(t)}" },
                UntrustedContent.note("from the MCP server “$id”"),
            ) + held,
        )
    }
}

/** How MCP tools are shown to the model: compact schemas that keep what a valid call needs (see [JsonSchemas]). */
internal object McpSchemas {
    /** Longest tool description shown in a list; mcp_list_tools with `tool` shows all of it. */
    const val DESCRIPTION_CHARS = 600

    fun description(t: McpTool): String {
        // Also offered as a deferred tool's description (McpDiscovery.cached), outside any marked block.
        val text = dev.locus.core.model.HiddenText.strip(t.description.orEmpty()).trim().replace(Regex("\\s+"), " ")
        return if (text.length <= DESCRIPTION_CHARS) text else text.take(DESCRIPTION_CHARS - 1).trimEnd() + "…"
    }

    fun compact(t: McpTool): JsonObject = visible(JsonSchemas.compact(t.schemaJson())) as JsonObject

    /** [t] with [scrub] run on its description and on every string of its arguments' schema. */
    fun scrubbed(t: McpTool, scrub: (String) -> String): McpTool {
        fun of(schema: JsonObject?) = schema?.let { strings(it, scrub) as JsonObject }
        return t.copy(
            description = t.description?.let(scrub),
            inputSchema = t.inputSchema.copy(properties = of(t.inputSchema.properties), defs = of(t.inputSchema.defs)),
        )
    }

    /** [e] with hidden characters taken out of every string (argument descriptions, enums, examples). */
    private fun visible(e: JsonElement): JsonElement = strings(e, dev.locus.core.model.HiddenText::strip)

    /** [e] with [change] run on every string value. */
    private fun strings(e: JsonElement, change: (String) -> String): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { strings(it.value, change) })
        is kotlinx.serialization.json.JsonArray -> kotlinx.serialization.json.JsonArray(e.map { strings(it, change) })
        is JsonPrimitive -> if (e.isString) JsonPrimitive(change(e.content)) else e
        else -> e
    }
}

/** The tool's input schema as one JSON Schema object, `$defs` included. */
internal fun McpTool.schemaJson(): JsonObject = buildJsonObject {
    put("type", "object")
    inputSchema.properties?.let { put("properties", it) }
    inputSchema.required?.takeIf { it.isNotEmpty() }?.let { r -> putJsonArray("required") { r.forEach { add(JsonPrimitive(it)) } } }
    inputSchema.defs?.let { put("\$defs", it) }
}

/** An mcp_call's arguments for the server's tool. */
private fun JsonObject.arguments(): JsonObject = this["arguments"] as? JsonObject ?: JsonObject(emptyMap())

private class McpCall(private val clients: McpClients) : Tool {
    override val risk = ToolRisk.NETWORK
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "mcp_call",
        "Call a tool on an MCP connector. Tools the server doesn't mark read-only ask the user first.",
        ObjectSchema()
            .string("connector", "MCP connector id.")
            .string("tool", "Tool name from mcp_list_tools.")
            .obj("arguments", "Tool arguments.")
            .build(),
    )
    override val emptyMeansNone = setOf("arguments")

    /**
     * "Home Assistant · Unlock Front door", "GitHub · Create issue": the server's name and what the call
     * does, in words. The raw connector id, tool name and arguments are in the card's details.
     */
    override fun describe(args: JsonObject): String {
        val id = args.str("connector").orEmpty()
        val tool = args.str("tool").orEmpty()
        val server = clients.displayName(id)
        val what = if (clients.homeAssistantRules(id) != null) HomeAssistantSafety.title(tool, args.arguments()) else McpNames.humanize(tool)
        return "$server · $what"
    }

    override suspend fun isObservation(args: JsonObject): Boolean = risk(args).isObservation && homeReason(args) == null

    override suspend fun mustConfirm(args: JsonObject): String? {
        val id = args.str("connector").orEmpty()
        val base = risk(args).confirmReason(id)
        // A Home Assistant server: physical-security calls always ask, with what's at stake on the card.
        val rules = clients.homeAssistantRules(id) ?: return base
        val tool = args.str("tool").orEmpty()
        HomeAssistantSafety.reason(rules, tool, args.arguments())?.let { return it }
        return base?.let { HomeAssistantSafety.describe(tool, args.arguments()) }
    }

    /** What a home's locks and doors do, and what the user asked Locus to always confirm, is theirs to decide. */
    override suspend fun reviewerClearance(args: JsonObject): ReviewerClearance =
        if (homeReason(args) != null) ReviewerClearance.USER_ONLY else ReviewerClearance.REVIEWER

    /** This tool, as the user approved it, with exactly these values ([McpExactCalls]); null for what must be asked every time. */
    override suspend fun rememberScope(args: JsonObject): ApprovalScope? {
        val connector = clients.connector(args.str("connector").orEmpty())
        val tool = find(args.str("connector").orEmpty(), args.str("tool").orEmpty())
        // Anything else in the call isn't on the card's line, so it can't be part of a rule either.
        val whole = args.keys.all { it in PARTS } && (args["arguments"] ?: JsonObject(emptyMap())) is JsonObject
        if (connector == null || tool == null || !whole) return null
        val allowed = homeReason(args) == null && McpExactCalls.allowed(tool.name, risk(args))
        return if (allowed) McpExactCalls.scope(connector, tool, args.arguments(), describe(args)) { clients.scrub(connector.id, it) } else null
    }

    private fun homeReason(args: JsonObject): String? =
        clients.homeAssistantRules(args.str("connector").orEmpty())?.let { HomeAssistantSafety.reason(it, args.str("tool").orEmpty(), args.arguments()) }

    /**
     * Arguments that don't fit the tool's schema (from the cached list) are sent back to the model with
     * what to fix, before anyone is asked and before the network call. A server that can't be reached isn't
     * judged here: the call itself says what went wrong.
     *
     * A connector that's gone, or a tool its latest list doesn't have, is refused here too: a chat keeps sending a
     * tool a server-side search found as it was found (core/llm `FrozenTools`), so the model can still call it after
     * its server was removed or dropped it, and the call must not reach anything.
     */
    override suspend fun precheck(args: JsonObject): String? {
        val id = args.str("connector").orEmpty()
        val name = args.str("tool").orEmpty()
        if (!clients.connected(id)) return "There's no MCP connector “$id” (it may have been removed), so “$name” wasn't called."
        // A tool whose definition changed (or that's new) since the user approved the server isn't called at all.
        runCatching { clients.tools(id) }
        // Not in the list Locus has: the server may have added it since, so ask once more before saying it's gone.
        if (clients.lists(id, name) == false) runCatching { clients.tools(id, refresh = true) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        clients.refusal(id, name)?.let { return "$it It wasn't called." }
        val tool = find(id, name)
            ?: return if (clients.lists(id, name) == false) "“$id” doesn't offer “$name” now, so it wasn't called." else null
        val arguments = args["arguments"] ?: JsonObject(emptyMap())
        val problems = JsonSchemas.problems(tool.schemaJson(), arguments)
        if (problems.isEmpty()) return null
        // The fixes first, each with the value sent and, where it can be worked out, what to send instead.
        return "Not called: the arguments don't fit $name's schema.\n" + problems.joinToString("\n") { "- $it" } +
            "\nCall again with only these fixed. Its schema: ${McpSchemas.compact(tool)}"
    }

    /**
     * The server tool's `arguments` with exact, safe type fixes for its own schema (`"5"` → 5 where it takes an
     * integer, see [JsonSchemas.coerce]), and `arguments` sent as a JSON string holding an object read as that
     * object. A tool Locus can't find (unknown, or the server unreachable) is left as it is.
     */
    override suspend fun coerce(args: JsonObject): dev.locus.core.agent.Coerced {
        val sent = args["arguments"]
        val parsed = (sent as? JsonPrimitive)?.takeIf { it.isString }
            ?.let { runCatching { dev.locus.core.llm.LlmJson.parseToJsonElement(it.content) as? JsonObject }.getOrNull() }
        val arguments = parsed ?: sent as? JsonObject
        val tool = if (arguments == null) null else runCatching { find(args.str("connector").orEmpty(), args.str("tool").orEmpty()) }.getOrNull()
        val fixed = if (tool == null || arguments == null) null else JsonSchemas.coerce(tool.schemaJson(), arguments)
        val unpacked = if (parsed != null && sent != null) listOf(dev.locus.core.agent.Coercion("arguments", sent, parsed, "object")) else emptyList()
        val changes = unpacked + fixed?.changes.orEmpty()
        val value = fixed?.value ?: arguments
        return if (changes.isEmpty() || value == null) dev.locus.core.agent.Coerced(args, emptyList()) else dev.locus.core.agent.Coerced(JsonObject(args + ("arguments" to value)), changes)
    }

    /** The tool from the cached list; a tool missing from it may be new, so the list is read once more. Null when unreachable or unknown. */
    private suspend fun find(id: String, name: String): McpTool? =
        runCatching { clients.tools(id) }.getOrNull()?.firstOrNull { it.name == name }
            ?: runCatching { clients.tools(id, refresh = true) }.getOrNull()?.firstOrNull { it.name == name }

    /** From the cached tool list; a server that can't be reached counts as not listing the tool. */
    private suspend fun risk(args: JsonObject): McpToolRisk {
        val id = args.str("connector").orEmpty()
        val name = args.str("tool").orEmpty()
        val tool = find(id, name)
        return McpToolRisk.of(name, tool?.annotations, clients.trusted(id), found = tool != null)
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        val arguments = args.arguments()
        val id = args.str("connector").orEmpty()
        val name = args.str("tool").orEmpty()

        // The last check before the call, and the only one Run anyway goes through. A server not listed in this run is
        // listed first ([McpClients.refusal]).
        suspend fun checked() {
            clients.refusal(id, name)?.let { throw ToolException("$it It wasn't called.") }
            // The whole list was read and the tool isn't in it: there's no definition to check either.
            if (clients.lists(id, name) == false) throw ToolException("“$id” doesn't offer “$name” now, so it wasn't called.")
        }
        checked()
        // Only a call that just reads may be retried after a refused sign-in.
        val progress = McpProgress(clients.displayName(id), currentCoroutineContext()[ToolCallContext]?.progress, { clients.scrub(id, it) })
        val result = try {
            clients.use(id, idempotent = risk(args).isObservation) {
                // Again on the connection the call goes out on: the list may have been dropped and read again since (the
                // connector's settings changed while the user was asked, risk() above listed it), so it's checked as it is now (#834).
                checked()
                it.callTool(name, arguments.mapValues { v -> v.value }, options = progress.options)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A server's error (a JSON-RPC error message, its stderr) goes to the model too: scrubbed the same
            // way, and marked like its results, since the server wrote it (#543).
            throw McpErrors.forModel(e, id) { clients.scrub(id, it) }
        } finally {
            progress.end()
        }
        return clients.toolResult(id, result.content, otherwise = result.structuredContent?.toString().orEmpty(), isError = result.isError == true)
    }

    private companion object {
        /** All a call is made of ([spec]). */
        val PARTS = setOf("connector", "tool", "arguments")
    }
}

/**
 * What the model reads when a call to an MCP server fails (#543). The server's own words (a JSON-RPC
 * error, a transport error quoting its reply, a local server's stderr) are marked like its results
 * ([UntrustedContent]: hidden characters removed, closing tags defused); Locus's own explanations ("ask
 * the user to sign in again", "the call may not have run") stay plain, so the model still follows them.
 */
internal object McpErrors {
    /** [text] from the server [connector], marked, for putting inside one of Locus's own messages. */
    fun server(text: String, connector: String): String =
        UntrustedContent.wrap(text.ifBlank { "(no message)" }, UntrustedContent.note("an error from the MCP server “$connector”"))

    /**
     * The [ToolException] for [e]: Locus's own [ToolException] as it is (server text in it was marked
     * where it was added), anything else as the server's words. Both pass through [scrub] first.
     */
    fun forModel(e: Exception, connector: String, scrub: (String) -> String): ToolException =
        if (e is ToolException) ToolException(scrub(e.message.orEmpty())) else ToolException(server(scrub("${e::class.simpleName}: ${e.message}"), connector))
}
