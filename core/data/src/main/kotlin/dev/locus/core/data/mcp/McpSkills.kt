package dev.locus.core.data.mcp

import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.auth.ServerReason
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.ServerSkillText
import dev.locus.core.agent.home.ServerSkills
import dev.locus.core.agent.home.SkillFrontmatter
import dev.locus.core.model.McpSkillNames
import dev.locus.core.model.runCatchingCancellable
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.GetSkillRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetSkillRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ListSkillsRequest
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.SKILLS_EXTENSION_ID
import java.nio.charset.CharacterCodingException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What Locus knows of a connector's skills in this run, for its page. */
data class McpSkillList(
    val phase: Phase,
    val skills: List<McpServerSkill> = emptyList(),
    val error: String? = null,
    /** The server said in this run that it has skills. */
    val offered: Boolean = false,
) {
    companion object {
        /** As many as tools ([McpToolPages.MAX_TOOLS]): past that nobody reads the list, and each one is hashed and kept in memory. */
        const val MAX_SKILLS = 1_000
    }

    enum class Phase {
        /** Asking the server whether it has skills at all: nothing to show for it yet. */
        CHECKING,
        LOADING,
        READY,

        /** The server has more skills than Locus reads ([MAX_SKILLS], within as many pages as [McpSkillSource] asks for). */
        PARTIAL,
        FAILED,

        /** The server says nothing of skills, as most do. */
        NOT_OFFERED,

        /** A local server that isn't running; looking at its page doesn't start it. */
        STOPPED,
    }

    /** Whether there is anything to say about skills: not for a server that has never offered one, or couldn't be asked. */
    val shown: Boolean get() = offered || skills.isNotEmpty()

    /** How many approved skills wait for the user. */
    val waiting: Int get() = skills.count { it.waiting }

    internal val defs: List<McpSkillDef> get() = skills.mapNotNull { it.def }
}

/** What a server sent for a file of a skill isn't what its entry says. */
class McpSkillFileDiffers(server: String) :
    ToolException("What “$server” sent isn't the file it lists in this skill (another size or SHA-256), so Locus didn't use it.")

/**
 * The skills MCP servers provide (docs/design/mcp-connectors.md, "Skills from servers"): their lists, the user's
 * approvals ([McpToolPinStore]) and what the model gets of them. Listing and approving fetch no file; each use asks the
 * server for the skill's entry again and holds it to the approval before a file is read ([McpSkillSource]).
 */
class McpSkills internal constructor(private val clients: McpClients, private val home: AgentHome) : ServerSkills {
    override val asksServers: Tool = McpListTools(clients)
    private val source = McpSkillSource(clients)
    private val _lists = MutableStateFlow<Map<String, McpSkillList>>(emptyMap())

    /** By connector id, for those whose skills were looked at in this run. */
    val lists: StateFlow<Map<String, McpSkillList>> = _lists

    /** Lists [id]'s skills afresh. A local server that isn't running stays so. */
    suspend fun refresh(id: String): Unit = withContext(Dispatchers.Default) {
        val connector = home.connector(id)?.takeIf { it.kind == "mcp" } ?: return@withContext forget(id)
        if (connector.isLocalMcp && clients.local.health.value[id] !is LocalMcpHealth.Running) return@withContext show(connector, McpSkillList.Phase.STOPPED)
        show(connector, McpSkillList.Phase.CHECKING)
        runCatchingCancellable { source.list(id, onOffered = { show(connector, McpSkillList.Phase.LOADING) }) }
            .onSuccess { (phase, defs) -> show(connector, phase, defs) }
            .onFailure { show(connector, McpSkillList.Phase.FAILED, error = source.plain(id, it)) }
    }

    /** Approves [skill] of [id] exactly as it was shown. */
    suspend fun approve(id: String, skill: McpServerSkill) {
        val connector = home.connector(id) ?: return
        val def = skill.def?.takeIf { it.problem == null } ?: return
        val pin = McpSkillRules.pin(def, McpSkillRules.place(connector), skill.label).run { copy(description = clients.scrub(id, description)) }
        clients.pins.changeSkills(id) { it + (def.uri to pin) }
        showAgain(connector)
    }

    /** Takes the approval of the skill at [uri] back. */
    suspend fun withdraw(id: String, uri: String) {
        clients.pins.changeSkills(id) { it - uri }
        home.connector(id)?.let { showAgain(it) }
    }

    /** The bytes of [file] of a skill of [id], for the user to read: nothing else is fetched. */
    suspend fun read(id: String, file: McpSkillFile): ByteArray = runCatchingCancellable { withContext(Dispatchers.Default) { source.fetch(id, file) } }
        .getOrElse { throw it as? McpSkillFileDiffers ?: ToolException(source.plain(id, it)) }

    fun forget(id: String) = _lists.update { it - id }

    // ---- For the model ([ServerSkills])

    override suspend fun names(): List<String> = McpSkillRules.lines(clients.pins.current(), home.connectors()).map { it.name }

    override suspend fun load(name: String): ServerSkillText {
        val (id, def) = approved(name)
        val text = source.text(id, def.files.first { it.uri == def.uri })
        val (front, body) = SkillFrontmatter.parse(text) ?: throw ToolException("“$name” has no frontmatter in its ${McpSkillDef.SKILL_MD}, so Locus didn't load it.")
        if (!def.saysTheSame(front)) throw ToolException("The ${McpSkillDef.SKILL_MD} of “$name” describes another skill than the one the user approved, so Locus didn't load it.")
        return ServerSkillText(clients.scrub(id, body), clients.displayName(id), def.files.filter { it.uri != def.uri }.map { it.path })
    }

    override suspend fun file(name: String, path: String): ServerSkillText {
        val (id, def) = approved(name)
        val file = def.files.firstOrNull { it.path == path.removePrefix("./") } ?: throw noSuchFile(def, clients.displayName(id))
        return ServerSkillText(clients.scrub(id, source.text(id, file)), clients.displayName(id))
    }

    /** The skill behind [name] as its server gives it now, once it is exactly what the user approved. */
    private suspend fun approved(name: String): Pair<String, McpSkillDef> {
        val connector = home.connector(McpSkillNames.connector(name).orEmpty())
        val approval = connector?.let { c -> clients.pins.current().skills[c.id]?.entries?.firstOrNull { it.value.label == McpSkillNames.label(name) } }
        if (connector == null || approval == null) throw ToolException("“$name” isn't a skill the user approved. They can look at a connector's skills in Library → Connectors. Approved ones: ${names().joinToString().ifEmpty { "none" }}.")
        val def = source.entry(connector.id, approval.key)
        if (approval.value.run { hash == def.hash && server == McpSkillRules.place(connector) }) return connector.id to def
        // Seen here first: the connector's page says so too.
        showAgain(connector, def)
        throw ToolException("“$name” isn't as the user approved it any more, so it's held back until they review it in Library → Connectors. Go on without it, or ask them to.")
    }

    private suspend fun showAgain(connector: Connector, seen: McpSkillDef? = null) {
        val now = _lists.value[connector.id] ?: McpSkillList(McpSkillList.Phase.READY)
        show(connector, now.phase, now.defs.filter { it.uri != seen?.uri } + listOfNotNull(seen), now.error)
    }

    /** One at a time, so a list read before an approval doesn't take the approval's place. */
    private val showing = Mutex()

    /** Puts [defs] (without them, the ones known so far) on the connector's page, against the approvals as they are now. */
    private suspend fun show(connector: Connector, phase: McpSkillList.Phase, defs: List<McpSkillDef>? = null, error: String? = null): Unit = showing.withLock {
        val pins = clients.pins.current().skills[connector.id].orEmpty()
        val before = _lists.value[connector.id]
        val offered = when (phase) {
            McpSkillList.Phase.LOADING, McpSkillList.Phase.READY, McpSkillList.Phase.PARTIAL -> true
            McpSkillList.Phase.NOT_OFFERED -> false
            else -> before?.offered == true
        }
        val skills = withContext(Dispatchers.Default) { McpSkillRules.states(defs ?: before?.defs.orEmpty(), pins, McpSkillRules.place(connector)) }
        _lists.update { it + (connector.id to McpSkillList(phase, skills, error, offered)) }
    }
}

/** The server named the files, so what it calls them is outside content too. */
private fun noSuchFile(def: McpSkillDef, server: String) = ToolException(
    "No such file in that skill.\n" + UntrustedContent.wrap(ServerSkillText.fileNames(def.files.map { it.path }), UntrustedContent.note("how the MCP server “$server” names the skill's files")),
)

/** What [McpSkills] asks servers: which skills they have, one skill's entry, and one file, checked against its entry. */
@OptIn(ExperimentalMcpApi::class)
internal class McpSkillSource(private val clients: McpClients) {
    /** [id]'s skills, and how the listing ended; [onOffered] once the server is known to have any to list. */
    suspend fun list(id: String, onOffered: suspend () -> Unit): Pair<McpSkillList.Phase, List<McpSkillDef>> = clients.use(id, idempotent = true) { client ->
        if (!offers(client)) return@use McpSkillList.Phase.NOT_OFFERED to emptyList()
        onOffered()
        pages(client)
    }

    private suspend fun pages(client: Client): Pair<McpSkillList.Phase, List<McpSkillDef>> {
        val defs = mutableListOf<McpSkillDef>()
        val sent = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = client.listSkills(ListSkillsRequest(cursor?.let { PaginatedRequestParams(cursor = it) }), ASKING)
            defs += page.skills.map(McpSkillDef::of)
            cursor = page.nextCursor
            val room = sent.size + 1 < MAX_PAGES && defs.size < McpSkillList.MAX_SKILLS
        } while (cursor != null && room && sent.add(cursor))
        val whole = cursor == null && defs.size <= McpSkillList.MAX_SKILLS
        return (if (whole) McpSkillList.Phase.READY else McpSkillList.Phase.PARTIAL) to defs.take(McpSkillList.MAX_SKILLS)
    }

    /** The skill at [uri] as [id]'s server gives it now. */
    suspend fun entry(id: String, uri: String): McpSkillDef = ask(id) { client ->
        if (!offers(client)) throw ToolException("“$id” doesn't offer skills any more.")
        McpSkillDef.of(client.getSkill(GetSkillRequest(GetSkillRequestParams(uri)), ASKING).skill)
    }

    /** [file]'s bytes, when they are the ones its entry names. */
    suspend fun fetch(id: String, file: McpSkillFile): ByteArray {
        val sent = ask(id) { it.readResource(ReadResourceRequest(ReadResourceRequestParams(file.uri)), FETCHING).contents }
        val bytes = sent.singleOrNull()?.let { McpFileSource.of(EmbeddedResource(it)) }?.bytes()
        if (bytes == null || bytes.size.toLong() != file.size || sha256(bytes) != file.digest) throw McpSkillFileDiffers(clients.displayName(id))
        return bytes
    }

    suspend fun text(id: String, file: McpSkillFile): String = try {
        fetch(id, file).decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        throw ToolException("This file isn't text, so it can't be read here.")
    }

    /** [e] for the user: without the markers the model's copy has, secrets or hidden characters. */
    fun plain(id: String, e: Throwable): String =
        ServerReason.clean(clients.scrub(id, UntrustedContent.forDisplay(e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName.orEmpty())))

    /** [block]'s answer from [id]'s server; a failure is told as for any other call to it ([McpErrors]). */
    private suspend fun <T> ask(id: String, block: suspend (Client) -> T): T = runCatchingCancellable { clients.use(id, idempotent = true, block) }
        .getOrElse { e -> throw if (e is Exception) McpErrors.forModel(e, id) { clients.scrub(id, it) } else e }

    private fun offers(client: Client) = client.serverCapabilities?.extensions?.containsKey(SKILLS_EXTENSION_ID) == true

    private companion object {
        /** A round trip each, and no one reads through more. */
        const val MAX_PAGES = 20

        /** For a list or an entry: a small answer, and a chat or the connector's page waits for it. */
        val ASKING = RequestOptions(timeout = 30.seconds)

        /** For a file, which may be large. */
        val FETCHING = RequestOptions(timeout = McpProgress.CALL_TIMEOUT)
    }
}
