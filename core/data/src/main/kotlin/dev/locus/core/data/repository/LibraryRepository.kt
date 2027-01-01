package dev.locus.core.data.repository

import dev.locus.core.data.mcp.SignInConsent
import dev.locus.core.agent.AgentErrorPhrase
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.ConnectorDescriptions
import dev.locus.core.agent.home.ConnectorKeys
import dev.locus.core.agent.mcp.McpOAuth
import dev.locus.core.data.R
import dev.locus.core.data.backup.LeftOutOfBackup
import dev.locus.core.data.connectors.ServiceSetupException
import dev.locus.core.data.connectors.refused
import dev.locus.core.data.mcp.ConnectorKeyOrigins
import dev.locus.core.data.connectors.ConnectionCheck
import dev.locus.core.data.connectors.ConnectorTemplate
import dev.locus.core.data.connectors.ServiceConnections
import dev.locus.core.data.mcp.HomeAssistantSafety
import dev.locus.core.linux.EngineInputException
import dev.locus.core.linux.EngineStateException
import dev.locus.core.linux.EngineText
import dev.locus.core.model.ServiceAddress
import dev.locus.core.data.mcp.LocalMcpHealth
import dev.locus.core.agent.home.GitHubSkillFetcher
import dev.locus.core.agent.home.MemoryHit
import dev.locus.core.agent.home.MemoryQuery
import dev.locus.core.agent.home.MemoryRef
import dev.locus.core.agent.home.NotedSave
import dev.locus.core.agent.home.UndoOutcome
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.home.SkillBundle
import dev.locus.core.agent.home.TitleIds
import dev.locus.core.agent.home.SkillImport
import dev.locus.core.agent.home.SkillImportException
import dev.locus.core.agent.home.SkillManifest
import dev.locus.core.agent.home.SkillManifestDiff
import dev.locus.core.agent.home.SkillReview
import io.ktor.client.HttpClient
import dev.locus.core.data.mcp.McpClients
import dev.locus.core.data.mcp.McpSignIn
import dev.locus.core.data.mcp.McpTemplate
import dev.locus.core.data.mcp.McpTemplates
import dev.locus.core.data.mcp.SavedKeys
import dev.locus.core.datastore.SecretStore
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Why [name] can't be the header or address parameter a key goes in, in the app's words. */
fun Connector.KeyNameProblem.text(name: String): EngineText = when (this) {
    Connector.KeyNameProblem.NOT_A_HEADER -> EngineText.Res(R.string.data_key_not_a_header)
    Connector.KeyNameProblem.NOT_A_PARAMETER -> EngineText.Res(R.string.data_key_not_a_parameter)
    Connector.KeyNameProblem.RESERVED_HEADER -> EngineText.Res(R.string.data_key_reserved_header, name)
}

/** What an imported skill's name clashes with, if anything. */
enum class SkillClash { None, Draft, Active }

/**
 * A connector as Library shows it. [missingSecrets] are vault secrets it names that aren't stored
 * yet; [health] is set for an active local MCP server.
 */
data class ConnectorEntry(
    val connector: Connector,
    val draft: Boolean,
    val hasSecret: Boolean,
    val missingSecrets: List<String> = emptyList(),
    val health: LocalMcpHealth? = null,
    /** For a remote connector: whether its key or sign-in may be sent to its own address. */
    val key: KeyState = if (hasSecret) KeyState.Ready else KeyState.Missing,
    /** Other active connectors that name the same key. */
    val sharedWith: List<String> = emptyList(),
)

/**
 * A remote connector's key or sign-in, as Library describes it. A key goes only to the address it
 * was saved for, so "saved" alone doesn't mean this connector can use it
 * (docs/design/mcp-connectors.md, "Keys belong to an address").
 */
sealed interface KeyState {
    /** Nothing saved (or no sign-in yet). */
    data object Missing : KeyState

    /** Saved for, or signed in to, this connector's own address (or it needs no auth). */
    data object Ready : KeyState

    /** Saved before Locus recorded addresses, and shared or ambiguous: the user confirms where it goes. */
    data object Unconfirmed : KeyState

    /** Saved for other addresses (or a sign-in issued for another server); never sent here. */
    data class Elsewhere(val where: List<String>) : KeyState
}

/** The chat a memory note was saved in, to link to from Library. */
data class MemoryChat(val id: String, val title: String)

/** One project's own memory (`projects/<id>/memory/`), as Library → Memory groups it. */
data class ProjectMemory(val projectId: String, val projectName: String, val topics: List<AgentHome.MemoryTopic>)

data class Library(
    /** General memory: what chats outside projects (and, by default, project chats too) read. */
    val memory: List<AgentHome.MemoryTopic>,
    /** Each project's own memory, for projects that have saved any, by project name. */
    val projectMemory: List<ProjectMemory> = emptyList(),
    /** For each chat id in [memory]'s and [projectMemory]'s provenance that still exists: the chat to open (a helper's parent chat). */
    val memoryChats: Map<String, MemoryChat> = emptyMap(),
    val skills: List<AgentHome.Skill>,
    val connectors: List<ConnectorEntry>,
    /** Helper (sub-agent) definitions: drafts waiting for review first, then active ones. */
    val agents: List<AgentHome.AgentDefinition> = emptyList(),
    /** Local MCP servers need Locus's Linux system; Library says so when it's missing. */
    val linuxInstalled: Boolean = true,
    /** Built-in integrations (ids) with a key saved in Settings → Integrations; names only, never values. */
    val savedIntegrationKeys: Set<String> = emptySet(),
    /** For each draft that would replace an active skill of the same name: how its manifest changes. */
    val skillUpdates: Map<String, SkillManifestDiff> = emptyMap(),
)

/** The notes a search in Library → Memory found: general memory's, then each project's that has any, best match first in each. */
data class MemoryMatches(val general: List<AgentHome.MemoryTopic>, val projects: List<ProjectMemory>) {
    val count: Int get() = general.size + projects.sumOf { it.topics.size }

    /** One of them shows as many as it can, so more notes may match. */
    val full: Boolean get() = general.size >= MAX || projects.any { it.topics.size >= MAX }

    companion object {
        /** The most notes shown from one memory; the index ranks no more. */
        const val MAX = 50
    }
}

/** What the agent has learned and built, for the Library screen. Drafts are approved here. */
@Singleton
class LibraryRepository @Inject constructor(
    private val home: AgentHome,
    private val secrets: SecretStore,
    private val mcp: McpClients,
    private val mcpSignIn: McpSignIn,
    private val linux: LinuxEnvironment,
    private val http: HttpClient,
    private val secretResolver: SecretResolver,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    /** Titles of the chats memory notes were saved in. */
    private val chats: dev.locus.core.database.ConversationDao,
    /** Project names, for grouping project memory. */
    private val projects: dev.locus.core.database.ProjectDao,
    /** Which address each connector key was saved for. */
    private val keyOrigins: ConnectorKeyOrigins,
    /** Where the one read behind [library] runs. */
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    /** Counts the changes and the collectors that began: a read is new enough for whoever asked at or before its version. */
    private val version = MutableStateFlow(0)

    private data class Inputs(
        val version: Int,
        val names: Set<String>,
        val health: Map<String, LocalMcpHealth>,
        val status: LinuxStatus,
        val projects: List<dev.locus.core.database.ProjectEntity>,
    )

    /** One read of everything: what it found or why it failed, and the [version] it was made for. */
    private class Read(val version: Int, val library: Result<Library>)

    /**
     * The library, read again as it changes ([refresh]). Reading it opens the vault and every note, skill, connector and
     * helper, so all collectors share one read, running only while there is one. Beginning to collect asks for a read, so
     * the notes, skills, connectors and helpers are never older than that; those who begin together get the same one. Key
     * names, Linux's and the servers' state and the projects are as last seen, and another read follows when they change.
     * Every read is emitted, also one that found the same: [LearningRepository.aboutYou] reads its own part again on each.
     */
    val library: Flow<Library> = readsFromNow().map { it.library.getOrThrow() }

    private fun readsFromNow(): Flow<Read> = flow {
        val from = version.updateAndGet { it + 1 }
        emitAll(reads.filter { it.version >= from })
    }

    @Volatile private var last = Library(memory = emptyList(), skills = emptyList(), connectors = emptyList())

    /**
     * [library] for a screen that shows only a little of it (Home's counts, a chat's connectors): what was read last at
     * once (nothing, right after a start), so the screen never waits for the vault (docs/design/app-start.md). A
     * read that fails is left out, and the next one that works follows; Library itself says so.
     */
    val libraryAtOnce: Flow<Library> = readsFromNow().mapNotNull { it.library.getOrNull() }.onStart { emit(last) }.distinctUntilChanged()

    private val reads: SharedFlow<Read> by lazy {
        combine(version, secrets.names, mcp.local.health, linux.status, projects.observeAll(), ::Inputs)
            .map { inputs -> Read(inputs.version, runCatchingCancellable { read(inputs) }.onSuccess { last = it }) }
            // A flow it reads from failed: whoever collects is told, and the next one to ask has it tried again.
            .retryWhen { e, _ ->
                val failed = version.value
                emit(Read(failed, Result.failure(e)))
                version.first { it > failed }
                true
            }
            .flowOn(ioDispatcher)
            .shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
    }

    private suspend fun read(inputs: Inputs): Library {
        val names = inputs.names
        val drafts = home.skillDrafts()
        val active = home.skills()
        val memory = home.memoryTopics()
        val projectMemory = inputs.projects
            .mapNotNull { p ->
                home.projectMemoryTopics(p.id).takeIf { it.isNotEmpty() }?.let { ProjectMemory(p.id, p.name.ifBlank { "Untitled project" }, it) }
            }
            .sortedBy { it.projectName.lowercase() }
        return Library(
            memory = memory,
            projectMemory = projectMemory,
            memoryChats = memoryChats(memory + projectMemory.flatMap { it.topics }),
            skills = drafts + active,
            skillUpdates = drafts.mapNotNull { draft ->
                val current = active.firstOrNull { it.name == draft.name } ?: return@mapNotNull null
                draft.name to SkillManifestDiff.between(
                    current.manifest, current.source?.contentHash ?: home.skillContentHash(current.name, draft = false), current.source,
                    draft.manifest, draft.source?.contentHash ?: home.skillContentHash(draft.name, draft = true), draft.source,
                )
            }.toMap(),
            connectors = home.connectors().let { active ->
                // Keys saved before addresses were recorded are tied first, so the cards say where each goes.
                runCatching { keyOrigins.migrate() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                home.connectorDrafts().map { entry(it, true, names, null, active) } + active.map { entry(it, false, names, inputs.health, active) }
            },
            agents = home.agentDrafts() + home.agents(),
            linuxInstalled = inputs.status == LinuxStatus.Ready,
            savedIntegrationKeys = dev.locus.core.agent.integrations.Integrations.all
                .filter { SecretStore.connectorSecret(it.secret) in names }.map { it.id }.toSet(),
        )
    }

    /** Lessons the after-task reflection queued after a run that read outside content (docs/design/learning.md). */
    val lessonProposals: dev.locus.core.agent.home.LessonProposals get() = home.lessonProposals

    /** The agent writes memory and drafts from its own tools; call after a run to pick those up. */
    fun refresh() {
        // In one step: a plain ++ can set the counter back under someone who began to collect meanwhile, who then waits for good.
        version.update { it + 1 }
    }

    /**
     * The notes of [library] that match [query], by the ranked search `memory_search` uses (docs/design/memory-search.md).
     * Null when [query] has nothing to search for yet: blank, only punctuation, or one Latin letter.
     */
    suspend fun searchMemory(query: String, library: Library): MemoryMatches? = withContext(ioDispatcher) {
        fun List<AgentHome.MemoryTopic>.matching(hits: List<MemoryHit>) = hits.mapNotNull { hit -> firstOrNull { it.name == hit.topic } }
        if (MemoryQuery.parse(query).isEmpty) return@withContext null
        MemoryMatches(
            general = library.memory.matching(home.searchMemory(query, MemoryMatches.MAX)),
            projects = library.projectMemory
                .map { it.copy(topics = it.topics.matching(home.searchProjectMemory(it.projectId, query, MemoryMatches.MAX))) }
                .filter { it.topics.isNotEmpty() },
        )
    }

    /** Saves a topic the user edited: in general memory, or in project [projectId]'s own memory. */
    suspend fun saveMemory(topic: String, summary: String, content: String, projectId: String? = null): Boolean = io {
        val by = dev.locus.core.agent.home.MemoryAuthor.USER
        if (projectId == null) home.saveMemory(topic, summary, content, by = by)
        else home.projectMemory(projectId).saveMemory(topic, summary, content, by = by)
    }

    /** Forgets a topic from general memory, or from project [projectId]'s memory. False when it was already gone. */
    suspend fun forgetMemory(topic: String, projectId: String? = null): Boolean = io {
        if (projectId == null) home.forgetMemory(topic) else home.projectMemory(projectId).forgetMemory(topic)
    }

    /**
     * Moves a project's topic to general memory, so every chat can use it (docs/design/projects.md,
     * "Memory"). A general topic of the same name is replaced; history keeps both. Throws when the
     * project no longer has it.
     */
    suspend fun moveMemoryToGeneral(projectId: String, topic: String) = io {
        if (!home.moveProjectMemoryToGlobal(projectId, topic)) {
            throw EngineStateException(EngineText.Res(R.string.data_library_memory_gone), "That note isn't in the project's memory any more.")
        }
    }

    /** Forgets a topic a chat read (its steps card), from the memory that chat uses. False when it was already gone. */
    suspend fun forgetMemoryRead(ref: MemoryRef, scope: ChatScopeSpec?): Boolean = io { home.memory(scope).forgetRead(ref) }

    /** Which of [refs] are still saved in the memory a chat with [scope] uses. */
    suspend fun memoryStillSaved(refs: Collection<MemoryRef>, scope: ChatScopeSpec?): Set<MemoryRef> =
        withContext(ioDispatcher) { home.memory(scope).let { view -> refs.filter(view::hasRead).toSet() } }

    /**
     * Undoes what a chat's "Noted" row shows ([save], made in [conversationId]) in the memory a chat with [scope]
     * writes, or in the profile (docs/design/learning.md). Only while it is as that save left it.
     */
    suspend fun undoNoted(conversationId: String, save: NotedSave, scope: ChatScopeSpec?): UndoOutcome = io {
        val key = dev.locus.core.agent.home.undoKey(conversationId, save.callId)
        if (save.profile) home.profile.undo(key) else home.memory(scope).primary.undo(key)
    }

    /** Which of [saves] (by call id) could still be undone: the note or profile is as each left it. */
    suspend fun notedUndoable(conversationId: String, saves: Collection<NotedSave>, scope: ChatScopeSpec?): Set<String> = withContext(ioDispatcher) {
        val keys = saves.associateBy { dev.locus.core.agent.home.undoKey(conversationId, it.callId) }
        val (profile, notes) = keys.entries.partition { it.value.profile }
        val open = home.profile.undoable(profile.map { it.key }) + home.memory(scope).primary.undoable(notes.map { it.key })
        open.mapNotNull { keys[it]?.callId }.toSet()
    }

    /** The chats memory notes were saved in, by id; a hidden helper chat links to the chat that started it. */
    private suspend fun memoryChats(memory: List<AgentHome.MemoryTopic>): Map<String, MemoryChat> =
        memory.mapNotNull { it.provenance?.chatId }.distinct().mapNotNull { id ->
            var chat = chats.get(id) ?: return@mapNotNull null
            if (chat.hidden) chat = chat.parentConversationId?.let { chats.get(it) } ?: return@mapNotNull null
            id to MemoryChat(chat.id, chat.title.ifBlank { "Untitled chat" })
        }.toMap()
    suspend fun approveSkill(name: String) = io { home.approveSkill(name) }
    suspend fun rejectSkill(name: String) = io { home.rejectSkill(name) }
    suspend fun removeSkill(name: String) = io { home.removeSkill(name) }
    /** Approves the draft [id], only as it was [shown]: one written again since is looked at first. */
    suspend fun approveConnector(id: String, shown: Connector? = null) {
        // Keys from before addresses were recorded are tied to the connectors approved so far, never to this draft.
        keyOrigins.migrate()
        io {
            if (shown != null && home.connectorDrafts().none { it == shown }) throw connectorChanged()
            home.approveConnector(id)
        }
        mcp.forget(id)
    }

    // ---- Skill import: fetch and check first, then save as a draft once any name clash is settled ----

    /** Downloads and checks a skill from a GitHub link. Nothing is saved. Throws [SkillImportException]. */
    suspend fun fetchSkill(url: String): SkillBundle = withContext(ioDispatcher) { GitHubSkillFetcher(http, secretResolver).fetch(url) }

    /** Reads and checks a skill zip the user picked. Nothing is saved. Throws [SkillImportException]. */
    suspend fun readSkillZip(uri: Uri): SkillBundle = withContext(ioDispatcher) {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "skill.zip"
        val input = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
            ?: throw SkillImportException(AgentErrorPhrase.SKILL_COULDNT_OPEN_FILE)
        input.use { SkillImport.readZip(it, name.take(200)) }
    }

    suspend fun skillClash(name: String): SkillClash = withContext(ioDispatcher) {
        when {
            home.hasSkill(name) -> SkillClash.Active
            home.hasSkillDraft(name) -> SkillClash.Draft
            else -> SkillClash.None
        }
    }

    /** The names that are taken: every active skill and draft. */
    suspend fun skillNames(): Set<String> = withContext(ioDispatcher) { (home.skills() + home.skillDrafts()).mapTo(HashSet()) { it.name } }

    /** Saves a checked import as a draft named [name]. It stays inactive until the user approves it. */
    suspend fun saveImportedSkill(bundle: SkillBundle, name: String) = io { home.draftImportedSkill(bundle, name) }

    /**
     * What the import sheet shows for [bundle]: its manifest in plain words and, when a skill of the
     * same name exists (the active one first, else a waiting draft), how the manifest changes.
     */
    suspend fun reviewImport(bundle: SkillBundle): SkillReview = withContext(ioDispatcher) {
        val active = home.skill(bundle.name)
        val previous = active ?: home.skillDrafts().firstOrNull { it.name == bundle.name }
        SkillReview.of(bundle, previous, previous?.let { home.skillContentHash(it.name, draft = active == null) })
    }

    /** The manifest of an active skill, which a chat that loaded it is held to (see [dev.locus.core.agent.SkillScope]). */
    suspend fun skillManifest(name: String): SkillManifest? = withContext(ioDispatcher) { home.skillManifest(name) }

    suspend fun skillFile(name: String, path: String, draft: Boolean): ByteArray? = withContext(ioDispatcher) { home.skillFileBytes(name, path, draft) }

    suspend fun approveAgent(name: String) = io { home.approveAgent(name) }
    suspend fun rejectAgent(name: String) = io { home.rejectAgent(name) }
    suspend fun removeAgent(name: String) = io { home.removeAgent(name) }
    suspend fun rejectConnector(id: String) {
        val draft = home.connectorDrafts().firstOrNull { it.id == id }
        io { home.rejectConnector(id) }
        draft?.let { deleteKeys(it) }
    }

    suspend fun removeConnector(id: String) {
        val connector = home.connector(id)
        io { home.removeConnector(id) }
        mcp.forget(id)
        // Adding it again is a first connect: its tools are pinned as they are then.
        mcp.pins.forget(id)
        mcp.local.protocols.forget(id)
        connector?.let { deleteKeys(it) }
    }

    /** Deletes the keys or the sign-in of [gone], a connector that was removed or rejected, unless another one or a draft uses them too. */
    private suspend fun deleteKeys(gone: Connector) {
        // Unknown for now: a key that may still be in use stays.
        val left = withContext(ioDispatcher) { home.allConnectors() } ?: return
        gone.secretNames.filterNot { name -> ConnectorKeys.reserved(name) || left.any { name in it.secretNames } }.forEach { name ->
            secrets.put(SecretStore.connectorSecret(name), null)
            keyOrigins.forget(name)
        }
        if (gone.auth.type == "oauth" && left.none { it.auth.type == "oauth" && it.auth.secret == gone.auth.secret }) mcpSignIn.forget(gone.auth.secret)
        refresh()
    }

    /** Runs [save], which stores the key [secret] and its connector: if that fails, the key and its address are what they were before. */
    private suspend fun keepingKey(secret: String, save: suspend () -> Unit) {
        val names = listOf(SecretStore.connectorSecret(secret), SecretStore.connectorKeyOrigins(secret))
        val before = names.map { it to secrets.get(it) }
        var saved = false
        try {
            save()
            saved = true
        } finally {
            if (!saved) withContext(NonCancellable) { before.forEach { (name, value) -> runCatching { secrets.put(name, value) } } }
        }
    }

    /**
     * MCP tools waiting for the user's approval, by connector id: new tools, and tools whose description,
     * arguments or hints changed since they were approved (docs/design/mcp-connectors.md, "Tool pinning").
     */
    val pendingTools: kotlinx.coroutines.flow.StateFlow<Map<String, List<dev.locus.core.data.mcp.PendingTool>>> get() = mcp.pins.pending

    /** MCP servers whose last tool listing stopped before the end of the list, and why (docs/design/mcp-connectors.md, "Tool lists in pages"). */
    val partToolLists: kotlinx.coroutines.flow.StateFlow<Map<String, dev.locus.core.data.mcp.McpListing.Partial>> get() = mcp.partLists
    /** Lists [id]'s tools afresh, and its skills when the user approved any, so a change made on the server shows up for review. */
    suspend fun checkTools(id: String): Boolean = mcp.check(id).also { if (id in mcp.pins.current().skills) mcp.skills.refresh(id) }

    /** The skills MCP servers provide (docs/design/mcp-connectors.md, "Skills from servers"). */
    val serverSkills: dev.locus.core.data.mcp.McpSkills get() = mcp.skills

    /** Approves [id]'s waiting tools, those that still are as they were [shown] (null: all): they reach chats created from now on. */
    suspend fun approveTools(id: String, shown: List<dev.locus.core.data.mcp.PendingTool>? = null) = mcp.pins.approve(id, shown)

    /**
     * A server the user adds themselves is trusted and active right away. Without a token, Locus
     * asks the server whether it needs OAuth and, if so, starts the browser sign-in ([consent] first, when it's on another site).
     * [sentAs] is how the token goes: bearer, or a header or address parameter with a name; its secret's name is set here.
     */
    suspend fun addMcpServer(
        name: String,
        url: String,
        token: String?,
        consent: SignInConsent = SignInConsent.None,
        sentAs: Connector.Auth = Connector.Auth("bearer"),
    ) {
        refuseUserInfo(url)
        Connector.keyNameProblem(sentAs)?.let { refuse(it.text(sentAs.name), "$it: ${sentAs.name}") }
        val id = TitleIds.from(name, "server", maxLength = 48)
        // Only the host: an address's user info, path or query can hold a key, and the model reads this.
        val description = ConnectorDescriptions.remote(url.trim())
        // A server that can't be reached or misdescribes its sign-in is reported, not saved without auth.
        if (token.isNullOrBlank() && mcpSignIn.requiresSignIn(url.trim())) {
            saveRemoteMcp(id, name, description, url, Connector.Auth("oauth", secret = "$id-oauth"), null, consent)
            return
        }
        val auth = if (token.isNullOrBlank()) Connector.Auth() else sentAs.copy(secret = "$id-token")
        saveRemoteMcp(id, name, description, url, auth, token)
    }

    /**
     * Adds a server from the template catalogue. A pasted [key] is sent the way the template says
     * (bearer, a named header or a URL parameter) and goes to the vault; without one, a server that
     * supports sign-in starts the browser sign-in, and one whose key is optional is added without.
     * [url] is the template's, possibly with options the user added. [env] is for a local server:
     * variable name and value.
     *
     * [useSavedKey] (the user tapped "Use the key saved for …" and saw where it goes) copies the
     * built-in integration's key into this connector's vault entry instead of [key]. The value stays
     * in the vault: it's never returned, shown or put in the connector file. See [SavedKeys].
     */
    suspend fun addMcpTemplate(
        template: McpTemplate,
        url: String = template.url,
        key: String? = null,
        env: List<Pair<String, String>> = emptyList(),
        useSavedKey: Boolean = false,
        consent: SignInConsent = SignInConsent.None,
    ) {
        template.local?.let { local ->
            addLocalMcpServer(template.name, local.command, emptyList(), env)
            return
        }
        val target = url.trim()
        requireHttps(template, target)
        refuseUserInfo(target)
        // Adding a template again replaces it; a different connector that happens to use the id is kept.
        val id = home.connector(template.id)?.takeIf { McpTemplates.official(it)?.id != template.id }?.let { "${template.id}-mcp" } ?: template.id
        if (useSavedKey) {
            val source = savedKeySource(template, target)
            val auth = template.key!!.auth("$id-token")
            keepingKey(auth.secret) {
                SavedKeys.copy(secrets, source, auth.secret)
                saveRemoteMcp(id, template.name, template.description, target, auth, token = null)
            }
            return
        }
        val pasted = key?.trim()?.takeIf { it.isNotEmpty() }
        when {
            pasted != null && template.key != null -> saveRemoteMcp(id, template.name, template.description, target, template.key.auth("$id-token"), pasted)
            template.signIn -> saveRemoteMcp(id, template.name, template.description, target, Connector.Auth("oauth", secret = "$id-oauth"), null, consent)
            template.key == null || template.key.optional -> saveRemoteMcp(id, template.name, template.description, target, Connector.Auth(), null)
            else -> throw IllegalArgumentException("${template.name} needs a ${template.key.label.lowercase()}.")
        }
    }

    private fun requireHttps(template: McpTemplate, target: String) {
        if (!target.startsWith("https://") || target.length <= "https://".length) {
            refuse(EngineText.Res(R.string.data_library_needs_https, template.name), "${template.name} needs an https:// address.")
        }
    }

    /**
     * Refuses an address with a user name or password in it (`https://me:pw@…`): the key belongs in the token field,
     * where it goes to the vault, not in an address that is saved, shown and backed up.
     */
    private fun refuseUserInfo(url: String) {
        if (ServiceAddress.hasUserInfo(url)) refuse(EngineText.Res(R.string.data_address_user_info), ServiceAddress.USER_INFO_ERROR)
    }

    /** The integration whose saved key [template] may use at [target], or a refusal saying why not. */
    private fun savedKeySource(template: McpTemplate, target: String): dev.locus.core.agent.integrations.Integration {
        val source = SavedKeys.source(template) ?: refuse(EngineText.Res(R.string.data_library_no_saved_key, template.name), "${template.name} can't use a saved key.")
        if (!SavedKeys.sameHost(template, target)) {
            refuse(
                EngineText.Res(R.string.data_library_saved_key_host, source.name, template.host),
                "The saved ${source.name} key only goes to ${template.host}. Keep that address, or paste a key instead.",
            )
        }
        return source
    }

    /** Refuses a setup the user can fix: [text] for the screen, [english] for logs. */
    private fun refuse(text: EngineText, english: String): Nothing = throw EngineInputException(text, english)

    private val services by lazy { ServiceConnections(http) }

    /**
     * The value to store for [template]'s key: the pasted key, `user:password` for basic auth, or for a
     * sign-in exchange (FreshRSS) the token the server returns, so the password itself isn't kept.
     */
    private suspend fun serviceSecret(template: ConnectorTemplate, base: String, username: String, key: String): String = when {
        template.auth.login == ConnectorTemplate.Login.GOOGLE_READER -> services.googleReaderLogin(base, username, key)
        template.auth.type == "basic" -> ConnectorKeys.basicValue(username, key)
        else -> key.trim().also { require(it.isNotEmpty()) { "Paste the ${template.auth.label.lowercase()}." } }
    }

    /** Test connection for a service template: one GET of its test path with the key, at [address]. */
    suspend fun testService(template: ConnectorTemplate, address: String, username: String, key: String): ConnectionCheck {
        val checked = ServiceAddress.check(address)
        val server = checked.url ?: return ConnectionCheck.Failed(checked.refused().text)
        val draft = template.connector(template.id, server, "test")
        val secret = try {
            serviceSecret(template, draft.baseUrl, username, key)
        } catch (e: IllegalArgumentException) {
            return ConnectionCheck.Failed((e as? ServiceSetupException)?.text ?: EngineText.Plain(e.message.orEmpty()))
        }
        return services.test(draft.baseUrl.trimEnd('/') + template.testPath, draft.auth, secret)
    }

    /**
     * Adds a connector from [template] for the user's server at [address], active right away: the user
     * set it up themselves. Its key goes to the vault, tied to that address only.
     */
    suspend fun addService(template: ConnectorTemplate, address: String, username: String, key: String) {
        val checked = ServiceAddress.check(address)
        val server = checked.url ?: throw checked.refused()
        val id = home.connector(template.id)?.takeIf { it.template != template.id }?.let { "${template.id}-2" } ?: template.id
        val secretName = "$id-token"
        val connector = template.connector(id, server, secretName)
        val value = serviceSecret(template, connector.baseUrl, username, key)
        secrets.put(SecretStore.connectorSecret(secretName), value)
        keyOrigins.saved(secretName, connector.baseUrl)
        io { home.addConnector(connector) }
    }

    /** Test connection for Home Assistant: a GET of its REST API root (`/api/`) with the token. */
    suspend fun testHomeAssistant(address: String, token: String): ConnectionCheck {
        val template = McpTemplates.byId(HomeAssistantSafety.TEMPLATE_ID)?.selfHosted ?: return ConnectionCheck.Failed(EngineText.Res(R.string.data_service_home_assistant_missing))
        val checked = ServiceAddress.check(address)
        val server = checked.url ?: return ConnectionCheck.Failed(checked.refused().text)
        if (token.isBlank()) return ConnectionCheck.Failed(EngineText.Res(R.string.data_service_home_assistant_no_token))
        return when (val result = services.test(server + template.testPath, Connector.Auth("bearer", secret = "test"), token.trim())) {
            is ConnectionCheck.Passed -> ConnectionCheck.Passed(EngineText.Res(R.string.data_service_home_assistant_passed, ConnectorKeys.host(ConnectorKeys.origin(server).orEmpty())))
            is ConnectionCheck.Failed -> result
        }
    }

    /**
     * Adds the user's Home Assistant as an MCP server: [address] plus `/api/mcp/assist` (only what they
     * exposed to Assist), or `/api/mcp` with [full] access. Its tools are listed once right away, which pins
     * them (first connect, docs/design/mcp-connectors.md "Tool pinning").
     */
    suspend fun addHomeAssistant(address: String, full: Boolean, token: String, rules: Connector.HomeAssistantRules) {
        val template = McpTemplates.byId(HomeAssistantSafety.TEMPLATE_ID) ?: return
        val hosted = template.selfHosted ?: return
        val checked = ServiceAddress.check(address)
        val server = checked.url ?: throw checked.refused()
        if (token.isBlank()) refuse(EngineText.Res(R.string.data_service_home_assistant_no_token), "Paste a long-lived access token.")
        rules.validate()
        val id = home.connector(template.id)?.takeIf { !HomeAssistantSafety.applies(it) }?.let { "${template.id}-2" } ?: template.id
        val url = server + (if (full) hosted.fullPath ?: hosted.path else hosted.path)
        val connector = Connector(
            id = id,
            kind = "mcp",
            name = template.name,
            description = if (full) HOME_ASSISTANT_FULL else HOME_ASSISTANT_ASSIST,
            baseUrl = url,
            auth = Connector.Auth("bearer", secret = "$id-token"),
            createdBy = "user",
            template = template.id,
            homeAssistant = rules,
        )
        secrets.put(SecretStore.connectorSecret(connector.auth.secret), token.trim())
        keyOrigins.saved(connector.auth.secret, url)
        io { home.addConnector(connector) }
        mcp.forget(id)
        // First connect: list (and so pin) its tools now, while the user is here. A failure shows on the row.
        runCatching { mcp.check(id) }
        refresh()
    }

    /** Changes a Home Assistant server's always-confirm rules. */
    suspend fun setHomeAssistantRules(id: String, rules: Connector.HomeAssistantRules) {
        rules.validate()
        val connector = home.connector(id)?.takeIf(HomeAssistantSafety::applies) ?: return
        io { home.addConnector(connector.copy(homeAssistant = rules)) }
    }

    /** Saves a remote MCP connector the user added (trusted, active), its [token] to the vault, and signs in for OAuth. */
    private suspend fun saveRemoteMcp(
        id: String,
        name: String,
        description: String,
        url: String,
        auth: Connector.Auth,
        token: String?,
        consent: SignInConsent = SignInConsent.None,
    ) {
        val connector = Connector(
            id = id,
            kind = "mcp",
            name = name.trim(),
            description = description,
            baseUrl = url.trim(),
            auth = auth,
            operations = emptyList(),
            createdBy = "user",
        )
        if (auth.type in ConnectorKeys.KEY_TYPES) {
            keepingKey(auth.secret) {
                if (!token.isNullOrBlank()) secrets.put(SecretStore.connectorSecret(auth.secret), token.trim())
                // The user added this key for this address (typed, or a saved key they chose to send here).
                keyOrigins.saved(auth.secret, url)
                io { home.addConnector(connector) }
            }
        } else {
            io { home.addConnector(connector) }
        }
        mcp.forget(id)
        if (auth.type == "oauth") signIn(id, consent)
    }

    /** Browser sign-in for an OAuth MCP connector. Throws with a readable message on failure. */
    suspend fun signIn(id: String, consent: SignInConsent = SignInConsent.None) {
        var connector = home.connector(id) ?: home.connectors().firstOrNull { it.id == id } ?: return
        // A connector from before sign-ins were tied to their connector may name a session another one
        // shares: signing in again gives it its own.
        val own = Connector.oauthSecret(id)
        if (connector.auth.type == "oauth" && connector.auth.secret != own) {
            connector = connector.copy(auth = connector.auth.copy(secret = own))
            io { home.addConnector(connector) }
        }
        mcpSignIn.signIn(connector.baseUrl, connector.auth.secret, consent)
        mcp.forget(id)
        refresh()
    }

    /**
     * Saves [value] as the vault secret [name]. With [connectorId] (a remote connector's Add key or
     * Replace key), the key is tied to that connector's address and sent nowhere else; a name other
     * connectors share is first replaced by one of this connector's own, so their keys are untouched. A
     * connector and a draft that updates it have one id: [address] is the one the user was shown, and when
     * neither is there any more nothing is saved.
     */
    suspend fun setConnectorSecret(name: String, value: String, connectorId: String? = null, address: String? = null) {
        val connector = connectorId?.let { shownConnector(it, name, address) }
        val draft = connector?.let { c -> home.connector(c.id) != c } == true
        if (connector != null && connector.local == null && connector.auth.type in ConnectorKeys.KEY_TYPES && connector.auth.secret == name) {
            val key = if (usedElsewhere(name, connector, draft)) unshareKey(connector, draft) else name
            secrets.put(SecretStore.connectorSecret(key), value.trim())
            keyOrigins.saved(key, connector.baseUrl)
            mcp.forget(connector.id)
            refresh()
            return
        }
        secrets.put(SecretStore.connectorSecret(name), value.trim())
        // A running local server keeps the old value in its environment: restart it on next use.
        home.connectors().filter { it.auth.secret == name || name in it.secretNames }.forEach { mcp.forget(it.id) }
        refresh()
    }

    /** The connector [id] with the key [name], or its draft, at the [address] the user was shown (null: any). The one in use comes first. */
    private fun shownConnector(id: String, name: String, address: String?): Connector? {
        val both = listOfNotNull(home.connector(id), home.connectorDrafts().firstOrNull { it.id == id })
        val shown = both.filter { address == null || it.baseUrl == address }
        if (address != null && shown.none { name in it.secretNames }) throw connectorChanged()
        return shown.firstOrNull { name in it.secretNames } ?: shown.firstOrNull()
    }

    private fun connectorChanged() =
        EngineStateException(EngineText.Res(R.string.data_library_connector_changed), "This connector changed since you opened it. Look at it again first.")

    /** Another connector uses the key [name], or [connector] is a [draft] and the one in use has the key for another address. */
    private fun usedElsewhere(name: String, connector: Connector, draft: Boolean): Boolean {
        val (same, others) = (home.connectors() + home.connectorDrafts()).filter { name in it.secretNames }.partition { it.id == connector.id }
        return others.isNotEmpty() || draft && same.any { ConnectorKeys.origin(it.baseUrl) != ConnectorKeys.origin(connector.baseUrl) }
    }

    /** Gives [connector] a key name of its own (`<id>-token`, numbered if taken) and saves it; returns the name. */
    private suspend fun unshareKey(connector: Connector, draft: Boolean): String {
        val used = (home.connectors() + home.connectorDrafts()).flatMap { it.secretNames }.toSet()
        val name = generateSequence(1) { it + 1 }.map { n -> if (n == 1) "${connector.id}-token" else "${connector.id}-token-$n" }
            .first { it !in used && secrets.get(SecretStore.connectorSecret(it)) == null }
        val renamed = connector.copy(auth = connector.auth.copy(secret = name))
        io { if (draft) home.draftConnector(renamed) else home.addConnector(renamed) }
        return name
    }

    /** The user confirmed that [id]'s saved key, from before addresses were recorded, may go to its address, the [address] they were shown. */
    suspend fun confirmConnectorKey(id: String, address: String? = null) {
        val connector = listOfNotNull(home.connector(id), home.connectorDrafts().firstOrNull { it.id == id })
            .firstOrNull { address == null || it.baseUrl == address } ?: if (address == null) return else throw connectorChanged()
        if (connector.local != null || connector.auth.type !in ConnectorKeys.KEY_TYPES) return
        keyOrigins.confirm(connector.auth.secret, connector.baseUrl)
        mcp.forget(id)
        refresh()
    }

    /**
     * A local MCP server (stdio) run in Linux. Adding it here is the user's approval, as with a
     * remote server. Each env var's value goes to the vault as `<id>-<name>`; the connector file
     * keeps only that name. Nothing starts until a chat uses it.
     */
    suspend fun addLocalMcpServer(name: String, command: String, args: List<String>, env: List<Pair<String, String>>) {
        val id = TitleIds.from(name, "server", maxLength = 48)
        val vars = env.filter { it.first.isNotBlank() }.map { (key, _) -> Connector.EnvVar(key.trim(), "$id-${AgentHome.slug(key).ifBlank { "env" }}") }
        val connector = Connector(
            id = id,
            kind = "mcp",
            name = name.trim(),
            // Never the command line: it can hold a key, and the model reads this.
            description = LOCAL_SERVER_DESCRIPTION,
            local = Connector.Local(command.trim(), args.map { it.trim() }.filter { it.isNotEmpty() }, vars),
            createdBy = "user",
        )
        connector.validate()
        env.filter { it.first.isNotBlank() && it.second.isNotBlank() }.forEach { (key, value) ->
            secrets.put(SecretStore.connectorSecret(vars.first { it.name == key.trim() }.secret), value.trim())
        }
        io {
            home.addConnector(connector)
            // A draft of it that a restore left incomplete is what the user has just entered again, by its name if its id is another.
            home.connectorDrafts().filter { d -> (d.id == id || d.name.equals(connector.name, ignoreCase = true)) && d.local?.let(LeftOutOfBackup::inCommand) == true }.forEach { home.rejectConnector(it.id) }
        }
        mcp.forget(id)
    }

    /** Starts a local server now, to check it works; failures show in its health. */
    suspend fun startLocalMcp(id: String) {
        val connector = home.connector(id)?.takeIf { it.isLocalMcp } ?: return
        runCatching { mcp.local.start(connector) }.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    suspend fun stopLocalMcp(id: String) = mcp.local.stop(id, "Stopped by you")

    private suspend fun entry(c: Connector, draft: Boolean, names: Set<String>, health: Map<String, LocalMcpHealth>?, active: List<Connector>): ConnectorEntry {
        if (c.local == null) {
            val key = keyState(c, names)
            val sharedWith = if (c.auth.type in ConnectorKeys.KEY_TYPES) active.filter { it.id != c.id && c.auth.secret in it.secretNames }.map { it.name } else emptyList()
            return ConnectorEntry(c, draft, key == KeyState.Ready, key = key, sharedWith = sharedWith)
        }
        val missing = c.secretNames.filter { SecretStore.connectorSecret(it) !in names }
        return ConnectorEntry(c, draft, missing.isEmpty(), missing, health?.let { it[c.id] ?: LocalMcpHealth.Stopped() })
    }

    /** Whether [c]'s key or sign-in exists and may be sent to its own address. */
    private suspend fun keyState(c: Connector, names: Set<String>): KeyState = runCatching {
        when (c.auth.type) {
            "none" -> KeyState.Ready
            "oauth" -> {
                val resource = if (SecretStore.mcpOAuthSession(c.auth.secret) in names) mcpSignIn.sessionResource(c.auth.secret) else null
                when {
                    resource == null -> KeyState.Missing
                    McpOAuth.covers(resource, c.baseUrl) -> KeyState.Ready
                    else -> KeyState.Elsewhere(listOf(resource))
                }
            }
            else -> {
                if (SecretStore.connectorSecret(c.auth.secret) !in names) return@runCatching KeyState.Missing
                val allowed = keyOrigins.read(c.auth.secret)
                when {
                    ConnectorKeys.origin(c.baseUrl) in allowed -> KeyState.Ready
                    allowed.isEmpty() -> KeyState.Unconfirmed
                    else -> KeyState.Elsewhere(allowed.map(ConnectorKeys::host))
                }
            }
        }
    }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else KeyState.Missing }

    private suspend fun <T> io(block: () -> T): T = withContext(ioDispatcher) { block() }.also { refresh() }

    /** The descriptions Locus writes for connectors the user adds; saved in English (the model reads them), worded by Library. */
    companion object {
        /** A remote MCP server's, followed by its host. */
        const val REMOTE_DESCRIPTION = ConnectorDescriptions.REMOTE

        /** A local MCP server's. */
        const val LOCAL_SERVER_DESCRIPTION = ConnectorDescriptions.LOCAL_SERVER

        /** How a local MCP server's description began before #752, followed by its command; still read, never written. */
        const val LOCAL_DESCRIPTION = ConnectorDescriptions.LOCAL_LEGACY
        const val HOME_ASSISTANT_FULL = "Your Home Assistant, with full access (every tool set you enabled)."
        const val HOME_ASSISTANT_ASSIST = "Your Home Assistant: the devices you exposed to Assist."
    }
}
