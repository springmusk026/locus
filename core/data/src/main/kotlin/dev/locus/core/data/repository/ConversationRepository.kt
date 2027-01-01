package dev.locus.core.data.repository

import dev.locus.core.agent.SystemPrompt
import dev.locus.core.agent.TranscriptStore
import dev.locus.core.data.acp.ExternalTitles
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.mcp.McpFirstChooser
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.search.ChatSearch
import dev.locus.core.data.search.ChatSearchHit
import dev.locus.core.data.search.SearchSource
import dev.locus.core.data.search.SearchText
import dev.locus.core.database.AuditDao
import dev.locus.core.database.AuditEntity
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.MessageDao
import dev.locus.core.database.MessageEntity
import dev.locus.core.database.TreeRow
import dev.locus.core.integrations.Integrations
import dev.locus.core.integrations.McpFirst
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.ChatThread
import dev.locus.core.model.MessageTree
import dev.locus.core.model.TreeNode
import dev.locus.core.model.effectiveModel
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.takeWhole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ConversationRepository @Inject constructor(
    private val conversations: ConversationDao,
    private val messages: MessageDao,
    private val audit: AuditDao,
    private val settings: SettingsRepository,
    private val home: AgentHome,
    /** Which built-in integrations a new chat reaches through their MCP servers instead (see [McpFirstChooser]). */
    private val mcpFirst: McpFirstChooser = McpFirstChooser.None,
    /** Projects, for chats started in one (docs/design/projects.md); null in tests without projects. */
    private val projects: ProjectRepository? = null,
    /** Whether a new chat on a model starts chat only (see [ChatOnlyRule]). */
    private val chatOnlyRule: ChatOnlyRule = ChatOnlyRule.Never,
    /** What browser steps' pages looked like (docs/design/browser.md, "The page as it was"): deleted with the chat. Null in tests without it. */
    private val browserPages: dev.locus.core.browser.BrowserPages? = null,
    /**
     * External-agent chats (docs/design/unified-agent-chats.md), for the user's lists only ([listed],
     * [listedEmptyIds], [searchListed]); null in tests without them.
     */
    private val externalChats: dev.locus.core.database.ExternalAgentChatDao? = null,
    /** The window a new chat's prompt is sized for, from the model it starts on (see [ChatWindowRule]). */
    private val windowRule: ChatWindowRule = ChatWindowRule.Saved,
    /** On-device KV caches saved per chat (docs/design/llamacpp.md): deleted with the chat, an edit or a rewind. Null in tests. */
    private val kvCache: dev.locus.core.ondevice.OnDeviceKvCache? = null,
    /**
     * Pictures MCP servers returned (docs/design/mcp-connectors.md, "Pictures in replies"): swept after a delete, since a
     * fork's copied messages may still show the deleted chat's. Null in tests without them.
     */
    private val connectorImages: dev.locus.core.data.mcp.ConnectorImages? = null,
    /** Keeps the pictures in models' replies (docs/design/reply-pictures.md). Null in tests without them. */
    private val replyPictures: dev.locus.core.data.mcp.ReplyPictureStore? = null,
    /** The agent's follow-ups (docs/design/scheduled-runs.md): a deleted chat's never run. Null in tests without them. */
    private val followUps: dev.locus.core.data.tasks.FollowUpPlans? = null,
) : TranscriptStore {

    /** A project's name, for a memory write's approval card (docs/design/memory-approval.md); null when unknown. */
    suspend fun projectName(projectId: String): String? = projects?.get(projectId)?.name?.takeIf { it.isNotBlank() }

    /**
     * The tool-discovery version new chats freeze ([dev.locus.core.model.Conversation.toolDiscovery]); null
     * makes them declare every tool, as chats made before discovery do. Tests of the full list set it to null.
     */
    internal var discoveryForNewChats: String? = dev.locus.core.model.DiscoveryTools.CURRENT

    /**
     * The user's Locus chats; helper (sub-agent), temporary and external-agent chats are hidden. This is what
     * the model may see (recent chats in a new chat's prompt, chat_history, memory suggestions) and what
     * recovery walks, so agent chats must never be in it. Lists use [listed].
     */
    val all: Flow<List<Conversation>> = conversations.observeVisible().map { list -> list.map { it.toModel() } }

    /**
     * The chats the user's lists show (home, search, projects, launcher shortcuts): [all] plus external-agent
     * chats (docs/design/unified-agent-chats.md). Never for anything the model reads.
     */
    val listed: Flow<List<Conversation>> = conversations.observeListed().map { list -> list.map { it.toModel() } }

    /** Ids of [listed] chats nobody wrote in yet: empty Locus chats and agent chats without a message from the user. */
    val listedEmptyIds: Flow<Set<String>> = externalChats?.let { dao -> combine(emptyIds(), dao.observeEmptyIds()) { own, agents -> own + agents } } ?: emptyIds()

    /** Each external-agent chat's agent ([dev.locus.core.database.ExternalAgentChatEntity.agentId]), by chat id. */
    val agentOfChat: Flow<Map<String, String>> =
        externalChats?.observeRows()?.map { rows -> rows.associate { it.conversationId to it.agentId } } ?: flowOf(emptyMap())

    /** Every chat, helpers included, for screens that account for work (Activity, Insights). */
    val allWithHelpers: Flow<List<Conversation>> = conversations.observeAll().map { list -> list.map { it.toModel() } }

    /** Ids of chats with no messages yet (opened and left), so lists can hide them. */
    val emptyIds: Flow<Set<String>> = emptyIds()

    private fun emptyIds(): Flow<Set<String>> = conversations.observeEmptyIds().map { it.toSet() }

    fun observe(id: String): Flow<Conversation?> = conversations.observe(id).map { it?.toModel() }

    /** Serialises writes that read the active leaf and then add to it. */
    private val writes = Mutex()

    private val reader = TranscriptReader(messages::observeVersion, messages::viewRows, TranscriptReader::decode)
    private val tallies = UsageTallyReader(messages::observeVersion, messages::usageRows)

    /**
     * The branch of the chat that's shown and continued, as a linear transcript, with where its messages
     * have alternatives. Other branches stay stored but are never shown or sent.
     *
     * For display: it emits only when this chat's messages or active leaf change, reads only new rows,
     * and its messages have no [Message.rawPayload] (see [TranscriptReader]). Requests use [history].
     */
    fun observeThread(id: String): Flow<ChatThread> = reader.observe(id)

    /** The active branch's messages (see [observeThread]). */
    fun observeMessages(id: String): Flow<List<Message>> = observeThread(id).map { it.messages }

    /** A helper chat's steps, tokens and requests ([UsageTally]), without reading its messages' content. */
    fun observeUsageTally(id: String): Flow<UsageTally> = tallies.observe(id)

    suspend fun get(id: String): Conversation? = conversations.get(id)?.toModel()

    suspend fun allOnce(): List<Conversation> = all.first()

    /** The active branch as a linear transcript: what the model is sent, recovered, compacted and searched. */
    suspend fun history(id: String): List<Message> = thread(id).messages

    /** Every message of the chat, on every branch, as [search] looks through them. */
    suspend fun allMessages(id: String): List<Message> = messages.tree(id).map { it.message.toModel() }

    suspend fun thread(id: String): ChatThread = messages.tree(id).toThread()

    /**
     * Starts a conversation, freezing today's system prompt, instructions, memory index and catalogs into it.
     * With [projectId], the chat belongs to that project: its instructions, memory scope and connector
     * list are frozen into the prompt too, and its default model is used unless [providerId] is given
     * explicitly with [explicitModel].
     *
     * A [temporary] chat ([Conversation.temporary]) is never in a project; its prompt leaves out the memory
     * index and the recent chats and says it's temporary instead. Its tool list is a normal chat's: memory
     * tools are refused at run time ([dev.locus.core.agent.ChatPolicy.temporaryDenial]), not removed. Fixed
     * here, for the chat's life (docs/design/temporary-chats.md).
     */
    suspend fun create(providerId: String?, projectId: String? = null, explicitModel: Boolean = false, temporary: Boolean = false): Conversation {
        val now = System.currentTimeMillis()
        val built = buildPrompt(providerId, projectId.takeUnless { temporary }, explicitModel, discoveryForNewChats, temporary)
        val entity = ConversationEntity(
            UUID.randomUUID().toString(), "New chat", built.providerId, built.system, now, now,
            modelOverride = built.model,
            mcpFirst = built.mcpFirst,
            projectId = built.project?.id,
            projectMemory = built.project?.memoryScope?.name,
            toolDiscovery = discoveryForNewChats,
            chatOnly = chatOnlyRule.startsChatOnly(built.providerId, built.model),
            // Kept out of the chat list, search and history like a helper's chat, but with no parent.
            hidden = temporary,
        )
        conversations.upsert(entity)
        if (built.project != null) projects?.touch(built.project.id)
        return entity.toModel()
    }

    private class BuiltPrompt(val system: String, val mcpFirst: String, val providerId: String?, val model: String?, val project: dev.locus.core.model.Project?)

    /**
     * Moves a chat into [projectId] (or out of projects with null) when that's cache-safe: only a chat
     * with no messages yet, whose prompt is then built again for the project. Returns false for a chat
     * that has messages: its frozen prompt and workspace paths can't change (docs/design/projects.md).
     */
    suspend fun moveToProject(id: String, projectId: String?): Boolean = writes.withLock {
        val chat = conversations.get(id) ?: return@withLock false
        if (messages.leaf(id) != null) return@withLock false
        // A temporary chat stays out of projects: it would read the project's memory.
        if (chat.hidden && chat.parentConversationId == null) return@withLock false
        val built = buildPrompt(chat.providerId, projectId, explicitModel = true, discovery = chat.toolDiscovery)
        conversations.setProject(id, built.project?.id, built.project?.memoryScope?.name, built.system, built.mcpFirst)
        true
    }

    /**
     * The window [providerId]'s [model] (null: its default) gives a new chat's prompt ([ChatWindowRule]): an on-device
     * model's own context, not the provider's saved one, which is its default model's (#586); on any other provider
     * the model's own window, as the meter and compaction use (#717). The provider's saved window only when the rule
     * knows none and the chat runs the default model, except on device, as before.
     */
    private suspend fun promptWindow(providerId: String?, model: String?): Int? {
        val p = settings.current().provider(providerId) ?: return null
        val window = windowRule.contextWindow(providerId, model)
        return if (p.format != ApiFormat.ON_DEVICE) {
            window ?: p.contextWindow?.takeIf { p.effectiveModel(model) == p.model }
        } else {
            window ?: p.contextWindow ?: dev.locus.core.ondevice.ON_DEVICE_CONTEXT_TOKENS
        }
    }

    /** [model]: the model the chat starts on when the caller already knows it (a chat moved or switched before its first message). */
    private suspend fun buildPrompt(
        providerId: String?,
        projectId: String?,
        explicitModel: Boolean,
        discovery: String?,
        temporary: Boolean = false,
        model: String? = null,
    ): BuiltPrompt {
        val current = settings.current()
        val custom = current.customInstructions
        val project = projectId?.let { projects?.get(it) }
        val projectPrompt = project?.let { projects?.promptFor(it) }
        // The project's default model, unless the caller chose one.
        val useProjectModel = project?.providerId != null && !explicitModel
        val chosenProvider = if (useProjectModel) project?.providerId else providerId
        val chosenModel = if (useProjectModel) project?.model else null
        // A few recent titles, so "our last chat" makes sense; frozen like the rest of the prompt.
        // A project-only chat sees only its project's chats.
        // Imported chats (ChatGPT, Claude) are left out: their titles were written outside Locus, and the
        // prompt is trusted text. The agent still finds them with chat_history_search, marked as outside content.
        val recentPool = allOnce().filter { it.title != "New chat" && !dev.locus.core.model.ImportedChats.isImported(it.id) }
            .filter { project == null || project.memoryScope != dev.locus.core.model.MemoryScope.PROJECT_ONLY || it.projectId == project.id }
        // A temporary chat doesn't see the user's other chats (docs/design/temporary-chats.md).
        val recent = if (temporary) "" else recentPool.take(8).joinToString("\n") { c ->
            "- “${c.title}” (id ${c.id}, last active ${java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, java.util.Locale.ENGLISH).format(java.util.Date(c.updatedAt))})"
        }
        // The prompt is sized for the chat's model when it starts: small windows (on-device Gemma) get a compact one.
        val window = promptWindow(chosenProvider, chosenModel ?: model)
        // Decided once, here: the chat's tool list is part of its cached prefix and never changes later.

        val chosen = runCatching { mcpFirst.choose() }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else emptyMap() }
            // A project that doesn't allow a vendor's MCP server keeps that vendor's built-in tools.
            .filterValues { connector -> projectPrompt?.allowedConnectors?.contains(connector) ?: true }
        val serverSkills = dev.locus.core.data.mcp.McpSkillRules.lines(current.mcpToolPins, home.connectors())
        val system = SystemPrompt.forNewChat(custom, { budget -> home.snapshot(budget, projectPrompt, withMemory = !temporary, serverSkills = serverSkills) }, window, recentChats = recent, agentName = home.agentName()) +
            McpFirst.promptNote(chosen.mapKeys { (id, _) -> Integrations.all.firstOrNull { it.id == id }?.name ?: id }).let { if (it.isEmpty()) "" else "\n\n$it" } +
            // A chat that finds the tools it rarely needs on demand says so (docs/design/tool-discovery.md); frozen like the rest.
            (if (discovery != null) "\n\n" + dev.locus.core.agent.ToolDiscovery.PROMPT_NOTE else "") +
            // Set once, here: a chat is temporary from its creation to its deletion.
            (if (temporary) "\n\n" + dev.locus.core.agent.ChatPolicy.TEMPORARY_PROMPT_NOTE else "")
        return BuiltPrompt(system, chosen.keys.sorted().joinToString("\n"), chosenProvider, chosenModel, project)
    }

    /** [modeNote], when set, rides on the message for the model only (see [dev.locus.core.model.ModeNote]). */
    /**
     * With [replacing] (an earlier user message's id), the new message is an edit of that one: a sibling
     * under the same parent, starting a new branch. Otherwise it's added at the end of the active branch.
     */
    suspend fun appendUserMessage(
        conversationId: String,
        text: String,
        attachments: List<Part.Attachment> = emptyList(),
        modeNote: String? = null,
        extraNotes: List<String> = emptyList(),
        replacing: String? = null,
        /** Outside text for the model alone, already marked (an element picked in the browser): kept out of the user's words. */
        results: List<String> = emptyList(),
        /**
         * A scheduled or event-triggered run's own prompt ([AgentRunner.runInBackground]): its run chat stays the task's.
         * Any other message is the user's (a send, Telegram, another app, an edit): the chat becomes theirs ([detachRun]).
         */
        ownRun: Boolean = false,
    ): Message {
        val parts = attachments + listOfNotNull(Part.Text(text).takeIf { text.isNotBlank() }) +
            results.map { Part.Text(dev.locus.core.model.ModeNote.result(it)) } +
            listOfNotNull(modeNote?.let { Part.Text(dev.locus.core.model.ModeNote.wrap(it)) }) +
            extraNotes.map { Part.Text(dev.locus.core.model.ModeNote.wrap(it)) }
        val message = Message(UUID.randomUUID().toString(), conversationId, Role.USER, parts, System.currentTimeMillis())
        if (replacing == null) {
            // The first message fixes the chat's tool list: settle it from the model it starts on, as known now.
            if (messages.leaf(conversationId) == null) settleChatOnly(conversationId)
            // Turned into a coding agent's chat meanwhile: the message isn't Locus's to keep (see [appendLocus]).
            if (!appendLocus(message)) return message
        } else {
            writes.withLock { messages.insertAsLeaf(message.toEntity(parentId = messages.parentOf(replacing)), message.createdAt) }
            // An edit: the saved on-device state covers the old message and what followed it.
            forgetOnDeviceState(conversationId)
        }
        // The message is stored: a write after it that fails (a full disk) mustn't fail the send, which would keep it twice (#873).
        runCatching {
            val conversation = conversations.get(conversationId)
            if (conversation != null && conversation.title == "New chat") {
                conversations.rename(conversationId, text.lineSequence().first().takeWhole(60).ifBlank { attachments.firstOrNull()?.name ?: "New chat" })
            }
            if (!ownRun && conversation?.runOfTaskId != null) conversations.detachRun(conversationId)
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        return message
    }

    /** The user renamed chat [id]: a task's run chat becomes theirs ([detachRun]). Automatic titles use [renameIf]. */
    suspend fun rename(id: String, title: String) {
        // Unlinked first: a process that dies in between leaves no chat with the user's name that its task may still delete.
        conversations.detachRun(id)
        conversations.rename(id, title)
    }

    /**
     * Names a scheduled or event-triggered run's new chat [id] and marks it as task [taskId]'s run chat, which the
     * task's retention may delete while the user hasn't touched it (docs/design/scheduled-runs.md, "Run chats").
     */
    suspend fun nameRunChat(id: String, title: String, taskId: String) = conversations.nameRunChat(id, title, taskId)

    /**
     * The user touched chat [id] (sent in it, pinned, renamed or locked it): if it was a task's run chat, it is the
     * user's own from now on, never deleted by the task's retention. Nothing for any other chat.
     */
    suspend fun detachRun(id: String) {
        conversations.detachRun(id)
    }

    /** Renames the chat to [title] only if its title is still [expected] (an automatic title never overwrites the user's). */
    suspend fun renameIf(id: String, expected: String?, title: String): Boolean =
        expected != null && conversations.renameIf(id, expected, title) > 0

    // ---- Branches ----------------------------------------------------------------------------------

    /** The last message of the active branch; null for an empty chat. */
    suspend fun activeLeaf(conversationId: String): String? = messages.leaf(conversationId)

    /**
     * Makes the branch end at [messageId] (which may be an inner message, e.g. the user message a
     * regenerated reply will follow). Nothing is removed; later messages stay reachable as a branch.
     */
    suspend fun setActiveLeaf(conversationId: String, messageId: String) = writes.withLock { conversations.setActiveLeaf(conversationId, messageId) }

    /** Shows the branch through [messageId]: its newest message becomes the leaf. Returns false if it isn't in this chat. */
    suspend fun switchBranch(conversationId: String, messageId: String): Boolean = writes.withLock {
        val rows = messages.tree(conversationId)
        val tree = MessageTree(rows.map { TreeNode(it.message.id, it.message.parentId) })
        if (messageId !in tree) return@withLock false
        conversations.setActiveLeaf(conversationId, tree.newestUnder(messageId))
        true
    }

    /**
     * Starts a new chat with the active branch up to [upTo] (included when [inclusive]). It keeps the
     * source's frozen system prompt and per-chat settings, so copied provider payloads stay valid; the
     * copies remember their source ([MessageEntity.copiedFrom]) so their usage isn't counted twice.
     * Returns null when [upTo] isn't on the active branch.
     */
    suspend fun fork(conversationId: String, upTo: String, inclusive: Boolean): Conversation? {
        // An imported archive can't be forked: the copy would be a Locus chat whose next turn sends another
        // assistant's messages to a provider (docs/design/import-chats.md). "Continue in Locus" reads it instead.
        if (dev.locus.core.model.ImportedChats.isImported(conversationId)) return null
        val source = conversations.get(conversationId) ?: return null
        val path = history(conversationId)
        if (path.none { it.id == upTo }) return null
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val copies = MessageTree.forkCopies(path, upTo, inclusive, id) { UUID.randomUUID().toString() }
        // Forked mid-step: answer calls that have no result yet, as recovery would, so the new chat can continue.
        val missing = dev.locus.core.agent.recoverTranscript(copies).missingResults
        val answer = if (missing.isEmpty()) null else Message(UUID.randomUUID().toString(), id, Role.TOOL, missing, now)
        val rows = copies.mapIndexed { i, copy -> copy.toEntity(parentId = copies.getOrNull(i - 1)?.id, copiedFrom = path[i].id) } +
            listOfNotNull(answer?.toEntity(parentId = copies.lastOrNull()?.id))
        // In one transaction: a stop in between leaves no chat without its messages.
        messages.saveNewChat(
            source.copy(
                id = id, title = forkTitle(source.title), createdAt = now, updatedAt = now, pinned = false, runOfTaskId = null,
                // A copy of a temporary chat is temporary too: its prompt has no memory and it says so.
                parentConversationId = null, parentCallId = null, agentType = null, agentStatus = null, hidden = source.hidden && source.parentConversationId == null,
                activeLeafId = rows.lastOrNull()?.id,
            ),
            rows,
        )
        // The copy uses the backup models the source may (docs/design/fallbacks.md, "Per project and chat").
        settings.copyChatBackupUse(conversationId, id)
        settings.copyLeftOut(conversationId, id, path.zip(copies).associate { (old, copy) -> old.id to copy.id })
        return conversations.get(id)?.toModel()
    }

    // ---- Helper (sub-agent) chats ------------------------------------------------------------------

    /** A hidden chat for a helper, linked to the parent's call that started it. */
    suspend fun createHelper(
        id: String,
        parentConversationId: String,
        parentCallId: String,
        agentType: String,
        title: String,
        providerId: String?,
        model: String?,
        systemPrompt: String,
        /** The parent's [Conversation.mcpFirst], so the helper declares the same tools as its chat. */
        mcpFirst: Set<String> = emptySet(),
        /** The parent's [Conversation.toolDiscovery], for the same reason. */
        toolDiscovery: String? = null,
        /** The parent's project, so its permissions apply to the helper too. */
        projectId: String? = null,
        projectMemory: dev.locus.core.model.MemoryScope? = null,
    ): Conversation {
        val now = System.currentTimeMillis()
        val entity = ConversationEntity(
            id = id, title = title, providerId = providerId, systemPrompt = systemPrompt, createdAt = now, updatedAt = now,
            mcpFirst = mcpFirst.sorted().joinToString("\n"),
            toolDiscovery = toolDiscovery,
            projectId = projectId, projectMemory = projectMemory?.name,
            modelOverride = model, parentConversationId = parentConversationId, parentCallId = parentCallId, agentType = agentType,
            agentStatus = dev.locus.core.model.SubagentStatus.RUNNING.wire, hidden = true,
        )
        conversations.upsert(entity)
        return entity.toModel()
    }

    suspend fun helpers(parentConversationId: String): List<Conversation> = conversations.children(parentConversationId).map { it.toModel() }

    fun observeHelperByCall(parentCallId: String): Flow<Conversation?> = conversations.observeByParentCall(parentCallId).map { it?.toModel() }

    suspend fun helpersWithStatus(status: dev.locus.core.model.SubagentStatus): List<Conversation> =
        conversations.helpersWithStatus(status.wire).map { it.toModel() }

    suspend fun countHelpers(parentConversationId: String, agentType: String): Int = conversations.countChildren(parentConversationId, agentType)

    suspend fun setHelperStatus(id: String, status: dev.locus.core.model.SubagentStatus) = conversations.setAgentStatus(id, status.wire)

    /** Later turns use this provider; earlier turns stay as they were (providers replay what they can). */
    suspend fun setProvider(id: String, providerId: String) = conversations.setProvider(id, providerId)

    /** Switches provider and model together; a null [model] means the provider's own default. */
    suspend fun setModel(id: String, providerId: String, model: String?) = writes.withLock {
        val override = model?.trim()?.takeIf { it.isNotEmpty() }
        val empty = messages.leaf(id) == null
        val before = if (empty) conversations.get(id) else null
        conversations.setProvider(id, providerId)
        conversations.setModelOverride(id, override)
        // Nothing has been sent yet, so the tool list can still follow the model the chat will start on.
        // Once the first message is in, it's fixed: changing it would break the cached prefix.
        if (empty) conversations.setChatOnly(id, chatOnlyRule.startsChatOnly(providerId, override))
        before?.let { resizePrompt(it, providerId, override) }
    }

    /**
     * An empty chat switched to a model whose prompt window ([promptWindow]) differs gets its prompt built again for
     * the new window: a prompt sized for a 16K default would fill most of an imported 4K model's context (#586), and
     * on any other provider a switch from the default to another model gets that model's window, the one the meter
     * and compaction use (#717). Helper chats keep theirs (built by the agent that
     * started them); a switch whose window doesn't change keeps its prompt.
     */
    private suspend fun resizePrompt(chat: ConversationEntity, providerId: String, model: String?) {
        if (chat.parentConversationId != null) return
        val was = promptWindow(chat.providerId, chat.modelOverride?.takeIf { it.isNotBlank() })
        if (was == promptWindow(providerId, model)) return
        val temporary = chat.hidden
        val built = buildPrompt(providerId, chat.projectId, explicitModel = true, discovery = chat.toolDiscovery, temporary = temporary, model = model)
        conversations.setProject(chat.id, built.project?.id, built.project?.memoryScope?.name, built.system, built.mcpFirst)
    }

    /** Sets an empty chat's [Conversation.chatOnly] from the model it's on now ([ChatOnlyRule]). */
    private suspend fun settleChatOnly(id: String) {
        val chat = conversations.get(id) ?: return
        val chatOnly = chatOnlyRule.startsChatOnly(chat.providerId, chat.modelOverride?.takeIf { it.isNotBlank() })
        if (chatOnly != chat.chatOnly) conversations.setChatOnly(id, chatOnly)
    }

    suspend fun setEffort(id: String, effort: dev.locus.core.model.Effort?) = conversations.setEffort(id, effort?.name)

    /**
     * The one-tap move of provider [providerId] from its old "high" to the model's own effort
     * (docs/design/cost.md#effort). Effort is part of the provider's cached prefix, so chats that already have
     * messages and follow the provider's setting first get the level they've been sending as their own: their
     * next request is byte for byte what it would have been, and their cache holds. New chats, and chats with
     * nothing sent yet, use the model's default. Returns how many chats kept their level; nothing changes
     * when the provider is gone or isn't offered the move.
     */
    suspend fun moveToModelDefaultEffort(providerId: String): Int {
        val current = settings.current()
        val provider = current.providers.firstOrNull { it.id == providerId } ?: return 0
        if (!dev.locus.core.model.EffortDefaults.offersModelDefault(current, provider)) return 0
        val level = dev.locus.core.model.Effort.fromWire(provider.effort)
        val kept = conversations.keepEffort(
            providerId = providerId,
            orphans = current.provider(null)?.id == providerId,
            known = current.providers.map { it.id },
            effort = level.name,
        )
        settings.useModelDefaultEffort(providerId)
        return kept
    }

    suspend fun setPlanMode(id: String, on: Boolean) = conversations.setPlanMode(id, on)

    suspend fun setDisabledTools(id: String, keys: Set<String>) = conversations.setDisabledTools(id, keys.sorted().joinToString("\n"))

    /**
     * Deletes the chat with its helper chats at any depth (their transcripts, usage and runs go with them, #532) in one
     * transaction, then what [forgetDeleted] clears. For a chat nothing was done in yet; a chat the user has goes
     * through [ChatDeleter], which clears everything kept beside it.
     */
    suspend fun delete(id: String) {
        forgetDeleted(deleteRows(id).ifEmpty { listOf(id) })
    }

    /** The rows of [delete] alone. Only through [ChatDeleter.delete]. Returns the chats deleted. */
    internal suspend fun deleteRows(id: String): List<String> = conversations.deleteTree(id)

    /** Chat [id] and its helper chats at any depth; empty when it's gone. */
    internal suspend fun tree(id: String): List<String> = conversations.tree(id)

    /** Those of [ids] the database has. */
    internal suspend fun existing(ids: Collection<String>): Set<String> = ids.chunked(ID_CHUNK).flatMapTo(HashSet()) { conversations.existingIds(it) }

    /**
     * Deletes those of [ids] that are still task [taskId]'s untouched run chats, checked in the same transaction, with
     * their helper chats: the rows alone. Returns the chats deleted, helpers included. Only through
     * [ChatDeleter.deleteRunChats].
     */
    internal suspend fun deleteRunChats(taskId: String, ids: List<String>): List<String> = conversations.deleteRunChats(taskId, ids)

    /**
     * What deleted chats [ids] leave in the settings (their "Allow for this chat" approvals, backup choices, hidden
     * replies and comparisons), their kept browser pages and on-device caches, and (in the background) the connector
     * pictures no remaining message shows. The pages go in the background too unless [io] is given: then they're gone on
     * return, and false says that one couldn't be deleted.
     */
    suspend fun forgetDeleted(ids: Collection<String>, io: kotlinx.coroutines.CoroutineDispatcher? = null): Boolean {
        settings.forgetChats(ids)
        val cleared = if (io == null) browserPages?.forgetSoon(ids) else kotlinx.coroutines.withContext(io) { browserPages?.forget(ids) }
        kvCache?.forget(ids)
        followUps?.takeIf { it.mayHave(ids) }?.let { plans -> kotlinx.coroutines.withContext(io ?: kotlinx.coroutines.Dispatchers.IO) { plans.forget(ids) } }
        connectorImages?.sweepSoon()
        return cleared != false
    }

    /**
     * At start-up: drops backup choices whose chat or project no longer exists, so the privacy map's counts stay true.
     * The choices are read before the rows, so one set meanwhile for a new chat is never taken for stale. A chat staged
     * for delete still has its row and keeps its choice. Nothing is pruned from a read that found no chat or no project
     * (more likely a database not ready than every one gone: deletes clear their own). Returns whether anything went.
     */
    suspend fun pruneBackupUse(): Boolean {
        val s = settings.current()
        if (s.chatBackupUse.isEmpty() && s.projectBackupUse.isEmpty()) return false
        val chats = conversations.observeAll().first().mapTo(HashSet()) { it.id }
        val projectIds = projects?.allOnce()?.mapTo(HashSet()) { it.id }
        val staleChats = if (chats.isEmpty()) emptySet() else s.chatBackupUse.keys - chats
        val staleProjects = if (projectIds.isNullOrEmpty()) emptySet() else s.projectBackupUse.keys - projectIds
        return settings.dropBackupUse(staleChats, staleProjects)
    }

    /**
     * Deletes the on-device KV cache saved for [conversationId] (an edit or a rewind changed what it covers). Only
     * time is at stake: llama.cpp keeps only the part of a saved cache that matches the new prompt.
     */
    suspend fun forgetOnDeviceState(conversationId: String) {
        kvCache?.invalidate(conversationId)
    }

    /** The user pinned or unpinned chat [id]: a task's run chat becomes theirs ([detachRun]). */
    suspend fun setPinned(id: String, pinned: Boolean) {
        conversations.setPinned(id, pinned)
        conversations.detachRun(id)
    }

    private val chatSearchSource: SearchSource =
        object : SearchSource {
            override suspend fun chats() = allOnce()

            override suspend fun messages(match: String, tokens: Int, limit: Int, skip: Collection<String>) =
                this@ConversationRepository.messages.search(match, tokens, limit, skip)

            override suspend fun shownBranch(conversationId: String): Set<String> {
                val links = this@ConversationRepository.messages.links(conversationId)
                val tree = MessageTree(links.map { TreeNode(it.id, it.parentId) })
                return tree.path(tree.leaf(links.firstOrNull()?.activeLeafId)).toSet()
            }

            override suspend fun isRanAnyway(id: String): Boolean {
                val parts = this@ConversationRepository.messages.partsOf(id)?.let { runCatching { json.decodeFromString(partsSerializer, it) }.getOrNull() }
                return parts != null && dev.locus.core.model.RanAnyway.of(Message(id, "", Role.USER, parts, 0)) != null
            }
        }

    private val chatSearch = ChatSearch(chatSearchSource)

    /**
     * The user's chats matching [query] (words match as prefixes, "quoted phrases" exactly), one per
     * chat with its newest matching message, newest first. Searches every branch's text and the titles;
     * helper chats are left out. With [projectId], only that project's chats; the messages [skip] aren't looked at.
     * See docs/design/search.md.
     */
    suspend fun search(
        query: String,
        limit: Int = ChatSearch.DEFAULT_LIMIT,
        snippetTokens: Int = ChatSearch.SNIPPET_TOKENS,
        projectId: String? = null,
        skip: Collection<String> = emptyList(),
    ): List<ChatSearchHit> = chatSearch.search(query, limit, snippetTokens, projectId, skip)

    /** [search] over [listed] chats instead: titles of agent chats match too. */
    private val listedSearch = ChatSearch(
        object : SearchSource by chatSearchSource {
            override suspend fun chats() = listed.first()
        },
    )

    /**
     * Search for the user's lists (home's search; docs/design/unified-agent-chats.md): [search] over [listed]
     * chats, plus external-agent chats whose transcript (the user's and the agent's words) has every term, each
     * with a snippet of its best matching message ([dev.locus.core.data.search.TranscriptSnippet]). Never for the
     * model: chat_history uses [search].
     *
     * The transcripts are read one by one, newest first, until [limit] of them match, which takes a while in a long
     * list. [ready] gets the hits of [search] before that, unless there are none.
     */
    suspend fun searchListed(
        query: String,
        limit: Int = ChatSearch.DEFAULT_LIMIT,
        snippetTokens: Int = ChatSearch.SNIPPET_TOKENS,
        ready: suspend (List<ChatSearchHit>) -> Unit = {},
    ): List<ChatSearchHit> {
        val hits = listedSearch.search(query, limit, snippetTokens)
        val parsed = dev.locus.core.data.search.SearchQuery.parse(query)
        // Like message text, transcripts are searched only for words of two letters or more.
        val longest = parsed.terms.flatMap { it.words }.maxByOrNull { it.length }
        val dao = externalChats
        if (dao == null || longest == null) return hits
        if (hits.isNotEmpty()) ready(hits)
        val found = hits.mapTo(HashSet()) { it.conversation.id }
        val chats = listed.first().associateBy { it.id }
        // Reading and decoding transcripts takes a while in a long list: off the caller's thread, and stopped with the search.
        val byTranscript = withContext(Dispatchers.Default) {
            val matching = mutableListOf<ChatSearchHit>()
            val candidates = dao.searchText(dev.locus.core.data.search.SearchQuery.fold(longest)).filter { it !in found }.mapNotNull { chats[it] }
            for (chat in candidates) {
                ensureActive()
                if (matching.size >= limit) break
                // One that can't be read whole or decoded is left out, not shown as empty.
                val row = runCatching { dao.load(chat.id) }.onFailure { if (it !is IllegalStateException) throw it }.getOrNull()
                val items = row?.let { dev.locus.core.data.acp.ExternalTranscript.read(it.transcript)?.items }
                if (items != null && parsed.matchesTitle(transcriptText(items))) {
                    matching += ChatSearchHit(chat, dev.locus.core.data.search.TranscriptSnippet.find(items, parsed, chat.updatedAt, snippetTokens.coerceIn(1, 64)))
                }
            }
            matching
        }
        return (hits + byTranscript).sortedByDescending { it.at }.take(limit)
    }

    /** What an agent chat's transcript says, the user's and the agent's words, for [searchListed]. */
    private fun transcriptText(items: List<dev.locus.core.data.acp.ExternalItem>): String = items.joinToString("\n") { item ->
        when (item) {
            is dev.locus.core.data.acp.ExternalItem.User -> item.text
            is dev.locus.core.data.acp.ExternalItem.Agent -> item.text
            else -> ""
        }
    }

    // ---- Imported chats (docs/design/import-chats.md) -------------------------------------------------

    /** Imported chats already here: id to (last update, pinned). */
    internal suspend fun importedStamps(): Map<String, dev.locus.core.database.ImportedStamp> = conversations.importedStamps().associateBy { it.id }

    /** Writes one imported chat and its messages in one transaction (replacing an older copy when [replacing]). */
    internal suspend fun saveImported(conversation: ConversationEntity, messages: List<MessageEntity>, replacing: Boolean) = writes.withLock {
        this.messages.saveImportedChat(conversation, messages, replacing)
    }

    /** Adds [message] at the end of the active branch and makes it the leaf. */
    override suspend fun append(message: Message) {
        appendLocus(message)
    }

    /**
     * [append], unless the chat is a coding agent's (docs/design/unified-agent-chats.md): one turned into an agent
     * chat by [adoptForAgent] while a send was on its way stores nothing. Checked under [writes], which the
     * conversion holds too, so either the message lands first (and the conversion is refused) or it isn't stored.
     */
    private suspend fun appendLocus(message: Message): Boolean = writes.withLock {
        // A chat deleted meanwhile: a run or helper that was still stopping stores its last rows after the delete
        // (AgentRunner.forget waits for them, but only so long). Dropped; its messages would fail the foreign key. The
        // delete doesn't take [writes], so the insert checks again in its own transaction (#852).
        val chat = conversations.get(message.conversationId) ?: return@withLock false
        if (chat.agentType == Conversation.EXTERNAL_AGENT) return@withLock false
        messages.insertAsLeafIfChat(message.toEntity(parentId = messages.leaf(message.conversationId)), message.createdAt)
    }

    /** Whether message [id] is stored, in any chat and on any branch. */
    suspend fun messageExists(id: String): Boolean = messages.exists(id)

    /** How [adoptForAgent] went. */
    enum class Adoption {
        /** The chat is the agent's now. */
        ADOPTED,

        /** Something was sent in it: it stays Locus's (a new agent chat is the way). */
        HAS_MESSAGES,

        /** Not a chat that can be an agent's: gone, a helper's, temporary, imported, already an agent's, or [adoptForAgent]'s row said no. */
        REFUSED,
    }

    /**
     * Turns empty chat [id] into a coding agent's in place (docs/design/unified-agent-chats.md, "Picking an agent"):
     * the agent's row from [row] (given the chat, so it can use its project; null refuses), then `agentType` and
     * `hidden`, which keep it out of everything the model reads. Its frozen prompt and model stay as they were and
     * are never sent. Under [writes], with the checks that it has no message and is the user's own, kept chat.
     */
    suspend fun adoptForAgent(id: String, row: suspend (Conversation) -> dev.locus.core.database.ExternalAgentChatEntity?): Adoption = writes.withLock {
        val dao = externalChats ?: return@withLock Adoption.REFUSED
        val chat = conversations.get(id)?.toModel() ?: return@withLock Adoption.REFUSED
        if (messages.leaf(id) != null) return@withLock Adoption.HAS_MESSAGES
        val refused = chat.external || chat.hidden || chat.parentConversationId != null || dev.locus.core.model.ImportedChats.isImported(id)
        val entity = if (refused) null else row(chat)?.takeIf { it.conversationId == id }
        if (entity == null) return@withLock Adoption.REFUSED
        dao.upsert(entity)
        conversations.setAgentType(id, Conversation.EXTERNAL_AGENT, hidden = true)
        Adoption.ADOPTED
    }

    /**
     * Undoes [adoptForAgent] while the user hasn't written to the agent: the agent's row goes, and the chat is Locus's
     * again with the prompt it was made with. False for an agent chat made as one (it has no Locus prompt), one
     * written in, or one whose transcript can't be read. The caller stops the agent first. A title the agent wrote
     * goes too, by the open chat's [titles] and those stored: later chats read a Locus chat's title as the user's.
     */
    suspend fun unadoptAgent(id: String, titles: ExternalTitles? = null): Boolean = writes.withLock {
        val dao = externalChats ?: return@withLock false
        val chat = conversations.get(id) ?: return@withLock false
        // A transcript that can't be read whole counts as written in: the chat stays the agent's.
        val row = runCatching { dao.load(id) }.onFailure { if (it !is IllegalStateException) throw it }.getOrNull() ?: return@withLock false
        val adopted = chat.agentType == Conversation.EXTERNAL_AGENT && chat.parentConversationId == null && chat.systemPrompt.isNotBlank()
        if (!adopted || !ExternalTranscript.unwritten(row.transcript)) return@withLock false
        // Before the chat is one that others list. A title the user gave it meanwhile stays.
        listOfNotNull(titles, ExternalTranscript.titles(row.transcript)).map { it.givenBack(chat.title) }.firstOrNull { it != chat.title }
            ?.let { conversations.renameIf(id, chat.title, it) }
        dao.delete(id)
        conversations.setAgentType(id, null, hidden = false)
        true
    }

    override suspend fun record(entry: AuditEntry) = audit.insert(entry.toEntity())

    override suspend fun keepPicture(conversationId: String, base64: String, n: Int): dev.locus.core.model.ToolExtra =
        replyPictures?.keep(conversationId, base64, n) ?: super.keepPicture(conversationId, base64, n)

    /** Deleted: its run stops at the next write or card ([dev.locus.core.agent.ChatDeleted]). */
    override suspend fun gone(conversationId: String): Boolean = conversations.get(conversationId) == null

    /**
     * The provider refused this chat's strict tool schemas ([dev.locus.core.llm.ChatEvent.StrictOff]): its version
     * gets [DiscoveryTools.STRICT_OFF], so its later runs send the same definitions as the request that went through.
     */
    override suspend fun strictOff(conversationId: String) = writes.withLock {
        val chat = conversations.get(conversationId) ?: return@withLock
        val loose = dev.locus.core.model.DiscoveryTools.withoutStrict(chat.toolDiscovery)
        if (loose != chat.toolDiscovery) conversations.setToolDiscovery(conversationId, loose)
    }

    /**
     * What the audit log says about [conversationId]'s tool calls that have no result: call id to decision, for those
     * that finished ([dev.locus.core.agent.recoverTranscript] after a restart).
     */
    suspend fun auditedDangling(conversationId: String, history: List<Message>): Map<String, ApprovalDecision> {
        // Paired by message: a call id an earlier step used and answered doesn't answer a later call with it (#521).
        val unanswered = dev.locus.core.model.ToolPairs.unanswered(history)
        val dangling = unanswered.map { it.second.id }.distinct()
        if (dangling.isEmpty()) return emptyMap()
        // The audit log is keyed by call id alone. An id that more than one step used (chats saved before ids were
        // unique) has entries from each: only those from the unanswered call's own step on count, never an
        // earlier step's, which would say a call that never started had run.
        val reused = history.flatMap { m -> m.toolCalls.map { it.id } }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        val since = unanswered.filter { it.second.id in reused }.groupBy({ it.second.id }, { it.first.createdAt }).mapValues { (_, at) -> at.min() }
        return dangling.chunked(500).flatMap { ids -> audit.forCalls(conversationId, ids) }
            .filter { e -> since[e.callId]?.let { e.startedAt >= it } ?: true }
            .mapNotNull { e -> ApprovalDecision.entries.firstOrNull { it.name == e.decision }?.let { e.callId to it } }
            .toMap()
    }

    fun observeAudit(limit: Int = 500): Flow<List<AuditEntry>> = audit.observeRecent(limit).map { list -> list.map { it.toModel() } }

    /**
     * The user's own chats ([all]'s, imported archives left out) whose shown branch ends on a finished reply: an assistant message with no tool
     * calls and no compaction checkpoint. Startup recovery has nothing to do in them, so it skips reading their
     * whole tree; it reads only the last message of each chat here. A chat whose last message can't be decoded
     * isn't in the set, so it's read in full as before.
     */
    suspend fun settledChats(): Set<String> = messages.activeLeaves().mapNotNullTo(HashSet()) { leaf ->
        leaf.conversationId.takeIf {
            leaf.role == Role.ASSISTANT.name && runCatching { json.decodeFromString(partsSerializer, leaf.partsJson) }.getOrNull()
                ?.none { it is Part.ToolCall || it is Part.Checkpoint } == true
        }
    }

    companion object {
        /** Well under SQLite's bound-variable limit. */
        private const val ID_CHUNK = 500

        /** How a message's parts are written in the database, for what reads them there itself (core/backup). */
        val json = Json { ignoreUnknownKeys = true; classDiscriminator = "kind" }
        val partsSerializer = ListSerializer(Part.serializer())

        internal fun ConversationEntity.toModel() = Conversation(
            id, title, providerId, systemPrompt, createdAt, updatedAt, pinned,
            modelOverride = modelOverride?.takeIf { it.isNotBlank() },
            effort = effort?.let { e -> dev.locus.core.model.Effort.entries.firstOrNull { it.name == e } },
            planMode = planMode,
            disabledTools = disabledTools.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            parentConversationId = parentConversationId,
            parentCallId = parentCallId,
            agentType = agentType,
            agentStatus = dev.locus.core.model.SubagentStatus.parse(agentStatus),
            hidden = hidden,
            mcpFirst = mcpFirst.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            toolDiscovery = toolDiscovery?.takeIf { it.isNotBlank() },
            projectId = projectId,
            projectMemory = dev.locus.core.model.MemoryScope.parse(projectMemory),
            chatOnly = chatOnly,
            activeLeafId = activeLeafId,
        )

        internal fun MessageEntity.toModel() = Message(
            id = id,
            conversationId = conversationId,
            role = Role.valueOf(role),
            parts = json.decodeFromString(partsSerializer, partsJson),
            createdAt = createdAt,
            format = format?.let(ApiFormat::valueOf),
            rawPayload = rawPayload,
            usage = usageJson?.let { runCatching { json.decodeFromString(dev.locus.core.model.TokenUsage.serializer(), it) }.getOrNull() },
            reply = if (providerId == null && model == null && firstTokenMs == null && totalMs == null && fallbackFrom == null) null
            else dev.locus.core.model.ReplyInfo(providerId, model, firstTokenMs, totalMs, fallbackFrom),
        )

        /** "Title (fork)", with a long title cut at a word so it doesn't end mid-word ("…prints th (fork)"). */
        internal fun forkTitle(title: String): String {
            val base = title.removeSuffix(FORK_SUFFIX).trim()
            if (base.length <= FORK_TITLE_MAX) return base + FORK_SUFFIX
            val cut = base.takeWhole(FORK_TITLE_MAX).substringBeforeLast(' ').ifBlank { base.takeWhole(FORK_TITLE_MAX) }
            return cut.trimEnd(' ', ',', '.', ';', ':', '-') + "…" + FORK_SUFFIX
        }

        private const val FORK_TITLE_MAX = 40

        internal const val FORK_SUFFIX = " (fork)"

        /** The active path of a chat's tree; only its messages are decoded. */
        internal fun List<TreeRow>.toThread(): ChatThread {
            if (isEmpty()) return ChatThread(emptyList())
            val tree = MessageTree(map { TreeNode(it.message.id, it.message.parentId) })
            val path = tree.path(tree.leaf(first().activeLeafId))
            val byId = associateBy { it.message.id }
            return ChatThread(path.map { byId.getValue(it).message.toModel() }, tree.branches(path), path.lastOrNull()?.let { tree.childrenOf(it).lastOrNull() })
        }

        internal fun Message.toEntity(parentId: String?, copiedFrom: String? = null) = MessageEntity(
            id = id,
            conversationId = conversationId,
            role = role.name,
            partsJson = json.encodeToString(partsSerializer, parts),
            createdAt = createdAt,
            format = format?.name,
            rawPayload = rawPayload,
            usageJson = usage?.let { json.encodeToString(dev.locus.core.model.TokenUsage.serializer(), it) },
            parentId = parentId,
            copiedFrom = copiedFrom,
            searchText = SearchText.of(role, parts),
            // Forks copy these too; Insights skips copies by [copiedFrom], so nothing is counted twice.
            providerId = reply?.providerId,
            model = reply?.model,
            firstTokenMs = reply?.firstTokenMs,
            totalMs = reply?.totalMs,
            fallbackFrom = reply?.fallbackFrom,
        )

        internal fun AuditEntry.toEntity() = AuditEntity(id, conversationId, callId, toolName, argumentsJson, decision.name, resultPreview, isError, startedAt, finishedAt)

        internal fun AuditEntity.toModel() = AuditEntry(id, conversationId, callId, toolName, argumentsJson, ApprovalDecision.valueOf(decision), resultPreview, isError, startedAt, finishedAt)
    }
}
