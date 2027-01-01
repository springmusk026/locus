package dev.locus.core.data.mcp

import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.ReviewerClearance
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.str
import dev.locus.core.model.McpResources
import dev.locus.core.model.ToolReach
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import dev.locus.core.model.runCatchingCancellable
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonObject

/**
 * The links each connector returned in each chat since Locus started, by the address the model was shown, with the one
 * the server sent. Reading one of these gives the server back only what it said itself, so it needs no question.
 */
class McpResourceLinks {
    private val seen = object : LinkedHashMap<String, Map<String, String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>) = size > MAX_PLACES
    }

    /** Remembers the links in [content] that [connector] returned in the chat [call] runs for; whether there were any. */
    fun add(connector: String, call: ToolCallContext?, content: List<ContentBlock>, secrets: McpSecrets): Boolean {
        val links = content.filterIsInstance<ResourceLink>().take(McpFiles.MAX_LINKS).associate { McpLinks.of(it, secrets::scrub).url to it.uri }
        if (links.isEmpty()) return false
        val place = place(connector, call)
        synchronized(seen) { seen[place] = (seen.remove(place).orEmpty() + links).entries.toList().takeLast(MAX_LINKS).associate { it.key to it.value } }
        return true
    }

    /** The server's own address of the link the model knows as [uri]; null when [connector] didn't return it in this chat. */
    fun of(connector: String, call: ToolCallContext?, uri: String): String? = synchronized(seen) { seen[place(connector, call)]?.get(uri) }

    private fun place(connector: String, call: ToolCallContext?) = "$connector ${call?.conversationId.orEmpty()}"

    private companion object {
        const val MAX_PLACES = 100
        const val MAX_LINKS = 200
    }
}

/**
 * An MCP server's [content] as the model and the step row get it: pictures checked and kept, files saved to the workspace
 * and links shown, never fetched ([McpPictures], [McpFiles]), the connector's secrets taken out, and the whole marked as
 * outside text. [otherwise] is the text when there is none in [content].
 */
internal suspend fun McpClients.toolResult(id: String, content: List<ContentBlock>, otherwise: String = "", isError: Boolean = false): ToolResult {
    // A local server's secrets, and the key a remote one was sent, never reach a saved file, a link, a name or the model, even if it exited after replying.
    val secrets = McpSecrets(secretsOf(id), local.secretsOf(null))
    val call = currentCoroutineContext()[ToolCallContext]
    val reply = try {
        pictures.read(content, call, id, secrets)
    } catch (_: OutOfMemoryError) {
        throw ToolException("The call ran, but Locus ran out of memory reading the pictures or files in its reply. Ask for fewer or smaller ones.")
    }
    // Neither reaches the model, even if a server returns them.
    val text = reply.text.ifBlank { otherwise }.let(local::scrub).let(secrets::scrub)
    // What an MCP server returns is written by the service and the people using it (issues, pages,
    // messages), so it's marked like web pages (see UntrustedContent).
    val note = UntrustedContent.note("from the MCP server “$id”") + reply.note +
        if (links.add(id, call, content, secrets) && offersResources(id)) LINKS_NOTE else ""
    return ToolResult(UntrustedContent.wrap(text.take(MAX_TEXT).ifBlank { "(no content)" }, note), isError = isError, images = reply.images, extras = reply.extras)
}

private const val MAX_TEXT = 40_000

/** On the same line as the block's note, so the step row hides it with that note. */
private const val LINKS_NOTE = " (If you need what's in a linked file, ${McpResources.TOOL} can read it from this server; find_tools has it.)"

/** Reads what an MCP server linked to (a `resource_link`) through that server, which alone may know how: `notes://today`, or an address behind its sign-in. */
internal class McpReadResource(private val clients: McpClients) : Tool {
    override val risk = ToolRisk.READ
    override val reach = ToolReach.INTERNET
    override val spec = ToolSpec(
        McpResources.TOOL,
        "Read a file, document or other resource that an MCP connector's tool returned as a link, through that same connector. " +
            "Text is returned; files and pictures are saved to the workspace and shown. An address the connector didn't return in this chat asks the user first.",
        ObjectSchema()
            .string("connector", "MCP connector id.")
            .string("uri", "The link's address, exactly as the connector returned it.")
            .build(),
    )

    override fun describe(args: JsonObject) = "${clients.displayName(args.str("connector").orEmpty())} · Read ${args.str("uri").orEmpty()}"

    private suspend fun linked(args: JsonObject): String? =
        clients.links.of(args.str("connector").orEmpty(), currentCoroutineContext()[ToolCallContext], args.str("uri").orEmpty())

    /** An address the model made up could carry something out, and a server may do anything when it's asked for one. */
    override suspend fun isObservation(args: JsonObject): Boolean = linked(args) != null

    override suspend fun mustConfirm(args: JsonObject): String? =
        if (linked(args) != null) null else "${args.str("connector")} didn't link to this address in this chat, so Locus can't tell where it came from."

    /** An address the connector didn't give goes to the reviewer in Auto, as other outgoing addresses do; otherwise the user decides, never the reviewer alone. */
    override suspend fun reviewerClearance(args: JsonObject): ReviewerClearance =
        if (linked(args) != null) ReviewerClearance.REVIEWER else ReviewerClearance.USER_UNLESS_AUTO

    override suspend fun precheck(args: JsonObject): String? = when {
        !clients.connected(args.str("connector").orEmpty()) -> "There's no MCP connector “${args.str("connector")}” (it may have been removed), so nothing was read."
        args.str("uri").isNullOrBlank() -> "Say which address to read: the link exactly as the connector returned it."
        else -> null
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        precheck(args)?.let { throw ToolException(it) }
        val id = args.str("connector").orEmpty()
        val uri = linked(args) ?: args.str("uri").orEmpty()
        val read = runCatchingCancellable { read(id, uri) }
            .getOrElse { e -> throw if (e is Exception) McpErrors.forModel(e, id) { clients.scrub(id, it) } else e }
        return clients.toolResult(id, read)
    }

    private suspend fun read(id: String, uri: String): List<ContentBlock> = clients.use(id, idempotent = true) { client ->
        if (client.serverCapabilities?.resources == null) throw ToolException("“$id” doesn't let Locus read its files this way.")
        client.readResource(ReadResourceRequest(ReadResourceRequestParams(uri)), RequestOptions(timeout = McpProgress.CALL_TIMEOUT))
            .contents.map { EmbeddedResource(it) }
    }
}
