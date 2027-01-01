package dev.locus.core.data.agent

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.LeftOut
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.tools.AgentProfile
import dev.locus.core.agent.tools.ChildRequest
import dev.locus.core.agent.tools.ContinueRequest
import dev.locus.core.agent.tools.HelperRecord
import dev.locus.core.agent.tools.PreparedChild
import dev.locus.core.agent.tools.SubagentBackend
import dev.locus.core.agent.tools.SubagentEngine
import dev.locus.core.agent.tools.SubagentPrompts
import dev.locus.core.agent.tools.SubagentState
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.BilledRequest
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** What [SubagentRunner] needs from the runner that owns chats ([AgentRunner]). */
interface SubagentParent {
    /** Queues a helper's approval request in the parent chat; true when the user allows it. */
    suspend fun requestApproval(parentConversationId: String, request: ApprovalRequest): Boolean

    /** As [requestApproval], with the reason the user gave on the card when they denied it. */
    suspend fun requestReply(parentConversationId: String, request: ApprovalRequest): dev.locus.core.agent.ApprovalReply =
        dev.locus.core.agent.ApprovalReply(if (requestApproval(parentConversationId, request)) dev.locus.core.agent.ApprovalAnswer.ALLOW else dev.locus.core.agent.ApprovalAnswer.DENY)

    /** Whether the chat's run now is one nobody waits for (a scheduled run, a follow-up's): its helpers don't pay for fast mode either. */
    fun unattended(parentConversationId: String): Boolean = false

    /** A background helper finished after (or while) its parent's turn ran and its report wasn't collected. */
    fun backgroundFinished(parentConversationId: String)

    /** Steering [notes] the user sent helper [label], which finished before reading them. */
    fun notesUndelivered(parentConversationId: String, label: String, notes: List<String>) {}

    /** Saves background helper [state]'s uncollected wrapped [report] past the process (#857); true when it was saved. */
    suspend fun keepReport(state: SubagentState, report: String): Boolean = false

    /**
     * Removes helper [agentId]'s saved report ([keepReport]): its chat went while it was being saved (#852), the user
     * stopped it meanwhile, or the helper was continued (its earlier report is no longer the one to deliver).
     */
    fun dropReport(agentId: String) {}

    /** The parent's call [callId] handed out [agentIds]' reports ([dev.locus.core.agent.tools.SubagentBackend.collected]). */
    fun collected(callId: String, agentIds: List<String>) {}
}

/** A helper as its row in the parent's steps card shows it. */
data class SubagentView(
    val agentId: String,
    val label: String,
    val type: String,
    val model: String,
    val providerName: String,
    val providerBaseUrl: String,
    val status: SubagentStatus,
    val steps: Int,
    val currentTool: String?,
    val tokens: Long,
    val waitingApproval: Boolean,
    val background: Boolean,
    /** Steering notes it hasn't read yet. */
    val pendingNotes: Int = 0,
    /** Why it stopped before finishing, when known (live in this process, or from its report). */
    val stop: dev.locus.core.model.HelperStop? = null,
    /** It stopped early and handed back what it had: its report is a partial result. */
    val partial: Boolean = false,
    /** What its requests cost so far, at models.dev prices ([dev.locus.core.agent.HelperSpend.label] is null when none is known). */
    val spend: dev.locus.core.agent.HelperSpend = dev.locus.core.agent.HelperSpend(),
    /** Its request waits for the phone's network. */
    val waitingNetwork: Boolean = false,
)

/**
 * The app side of helpers (sub-agents): each one gets a hidden chat linked to the parent's call, a
 * model (the chat's, or the helper model), and the parent's exact tool registry. The orchestration
 * (limits, leases, reports) is [SubagentEngine] in core/agent.
 */
@Singleton
class SubagentRunner @Inject constructor(
    @param:ApplicationScope private val scope: CoroutineScope,
    private val access: ProviderAccess,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val tools: ToolCatalog,
    private val helper: HelperModel,
    private val home: AgentHome,
    private val workspace: Workspace,
    private val usage: dev.locus.core.data.repository.UsageLog,
    private val directory: dev.locus.core.data.repository.ModelDirectory,
) : SubagentBackend {
    val engine = SubagentEngine(this, scope)

    @Volatile
    var parent: SubagentParent? = null

    override fun profile(type: String): AgentProfile? =
        AgentProfile.BUILT_IN.firstOrNull { it.type == type } ?: home.agent(type)?.let(AgentProfile::from)

    override fun profiles(): List<AgentProfile> = AgentProfile.BUILT_IN + home.agents().mapNotNull(AgentProfile::from)

    override suspend fun childCount(parentConversationId: String, type: String): Int = conversations.countHelpers(parentConversationId, type)

    override suspend fun prepare(request: ChildRequest): PreparedChild {
        val parentChat = conversations.get(request.parentConversationId) ?: throw ToolException("This chat no longer exists.")
        val current = settings.current()
        val base = current.provider(parentChat.providerId) ?: throw ToolException("No model provider is set up.")
        val chat = chatProvider(base, parentChat)
        val profile = request.profile
        // A chosen helper model its maker switched off: the helper runs on the chat's model (providerFor) and its report says why.
        val retired = if (request.helperModel && !request.fork) helper.retiredChoice(chat, parentChat.id) else null
        var provider = when {
            request.fork -> chat
            request.helperModel -> helper.providerFor(chat, parentChat.id)?.let { h -> h.copy(maxOutputTokens = current.provider(h.id)?.maxOutputTokens ?: chat.maxOutputTokens) } ?: chat
            profile.model != AgentProfile.MODEL_SAME && profile.model != AgentProfile.MODEL_HELPER -> chat.copy(model = profile.model)
            else -> chat
        }
        // A helper always calls tools. When the helper model, or the profile's own model, is known not to,
        // the helper runs on the chat's model instead (a fork already does).
        if (provider !== chat && !servesHelper(directory.capabilities(provider, provider.model))) provider = chat
        // On-device models run one request at a time and are slow; helpers would stall the chat.
        if (provider.format == ApiFormat.ON_DEVICE) {
            throw ToolException("Helpers need a cloud model, and this chat runs on the on-device model. Do the work yourself.")
        }
        // A fork keeps the chat's effort (it's part of the cached prefix); fresh helpers use their profile's.
        if (!request.fork) profile.effort?.wireValue(provider.format)?.let { provider = provider.copy(effort = it) }
        if (unattended(request.parentConversationId)) provider = provider.copy(fast = false)
        access.missing(provider)?.let { throw ToolException(it) }

        val system = if (request.fork) parentChat.systemPrompt else SubagentPrompts.system(profile)
        val child = conversations.createHelper(
            id = request.agentId,
            parentConversationId = request.parentConversationId,
            parentCallId = request.parentCallId,
            agentType = profile.type,
            title = request.label,
            providerId = provider.id,
            model = provider.model,
            systemPrompt = system,
            mcpFirst = parentChat.mcpFirst,
            toolDiscovery = parentChat.toolDiscovery,
            // The helper is part of its chat's project: the same permissions apply to it.
            projectId = parentChat.projectId,
            projectMemory = parentChat.projectMemory,
        )
        // The chat was deleted while the helper was being set up (#852): its row goes too (the delete may have missed
        // it), and the helper doesn't start.
        if (conversations.get(request.parentConversationId) == null) {
            conversations.delete(child.id)
            throw ToolException("This chat no longer exists.")
        }
        val now = System.currentTimeMillis()
        val taskText = if (request.fork) {
            "$FORK_INTRO (${request.label}). Everything above is the main chat so far, " +
                "for context only. Do just the task below, then reply with your report.\n\n${SubagentPrompts.system(profile)}\n\n<task>\n${request.task}\n</task>"
        } else {
            request.task
        }
        val task = Message(UUID.randomUUID().toString(), child.id, Role.USER, listOf(Part.Text(taskText)), now)
        // Only the task is kept in the helper's chat; a fork's copy of the parent transcript lives in memory.
        conversations.append(task)
        val prefix = if (request.fork) forkPrefix(request) else emptyList()
        val priceOf = pricesAt(provider)
        val permissions = RunPolicy(tools, current, parentChat.projectId, settings::current)
        return PreparedChild(
            conversation = child,
            history = prefix + task,
            // Its requests count as its chat's for an added field's {chat_id}.
            model = access.chatModel(provider, conversationId = request.parentConversationId),
            modelName = provider.model,
            providerName = provider.name,
            providerBaseUrl = provider.baseUrl,
            capabilities = directory.sees(provider),
            // The parent chat's list (the helper chat copies its choice), so a fork shares its cached prefix.
            tools = tools.forChat(child),
            userPolicy = permissions::policy,
            userDenial = permissions::denial,
            userAsked = permissions::askedByChoice,
            store = conversations,
            forkPrefix = prefix,
            compaction = compactionSetup(provider, current, directory.price(provider), modelWindow = directory.compactionWindow(provider, current)),
            priceOf = priceOf,
            spill = tools.outputSpill,
            coldClearing = current.clearColdToolResults,
            note = retired?.let { (model, status) -> retiredHelperNote(model, status, provider.model) },
        )
    }

    override fun compacted(state: SubagentState, event: dev.locus.core.agent.AgentEvent.Compacted) {
        scope.launch {
            usage.record(dev.locus.core.model.UsageSource.COMPACTION, state.agentId, event.providerId, event.model, event.usage, event.durationMs)
        }
    }

    override fun summaryUnused(state: SubagentState, event: dev.locus.core.agent.AgentEvent.SummaryUnused) {
        scope.launch {
            usage.record(dev.locus.core.model.UsageSource.COMPACTION, state.agentId, event.providerId, event.model, event.usage, event.durationMs)
        }
    }

    override fun attemptBilled(state: SubagentState, event: dev.locus.core.agent.AgentEvent.AttemptBilled) {
        val source = if (event.summary) dev.locus.core.model.UsageSource.COMPACTION else dev.locus.core.model.UsageSource.HELPER
        scope.launch {
            usage.record(source, state.agentId, event.providerId, event.model, event.usage, null)
        }
    }

    override suspend fun helper(agentId: String): HelperRecord? {
        val row = conversations.get(agentId)?.takeIf { it.hidden && it.parentConversationId != null } ?: return null
        val history = conversations.history(agentId)
        return HelperRecord(
            agentId = row.id,
            parentConversationId = row.parentConversationId,
            parentCallId = row.parentCallId,
            type = row.agentType.orEmpty(),
            label = row.title,
            status = row.agentStatus,
            fork = history.firstOrNull { it.role == Role.USER }?.parts?.filterIsInstance<Part.Text>()?.firstOrNull()?.text?.startsWith(FORK_INTRO) == true,
            steps = history.count { it.role == Role.ASSISTANT },
            tokens = history.sumOf { m -> m.usage?.let(dev.locus.core.model.TaskBudget::budgetTokens) ?: 0L },
            spend = spendOf(history.mapNotNull { m -> m.usage?.let { BilledRequest(it, m.reply?.providerId, m.reply?.model, dev.locus.core.model.RequestCost.sentAt(m.createdAt, m.reply?.totalMs)) } }),
        )
    }

    override suspend fun prepareContinue(request: ContinueRequest): PreparedChild {
        val helperChat = conversations.get(request.helper.agentId) ?: throw ToolException("That helper's chat no longer exists.")
        val previous = request.previous
        val current = settings.current()
        // Started while the user was there and continued when nobody is: the same model without fast mode.
        val slower = unattended(request.parentConversationId) && current.provider(helperChat.providerId)?.fast == true
        // In this process: the very model the helper ran on. After a restart: rebuilt from its saved chat.
        val model: dev.locus.core.llm.ChatModel
        val modelName: String
        val providerName: String
        val providerBaseUrl: String
        val compaction: dev.locus.core.agent.CompactionSetup?
        val priceOf: (String, Long) -> dev.locus.core.model.ModelPrice?
        val capabilities: dev.locus.core.llm.ModelCapabilities
        if (previous != null && !slower) {
            compaction = previous.compaction
            priceOf = previous.priceOf
            capabilities = previous.capabilities
            model = previous.model
            modelName = previous.modelName
            providerName = previous.providerName
            providerBaseUrl = previous.providerBaseUrl
        } else {
            if (request.helper.fork && previous == null) throw ToolException("A forked helper can't be continued after Locus restarted.")
            val provider = savedProvider(helperChat, request)
            model = access.chatModel(provider, conversationId = helperChat.parentConversationId ?: helperChat.id)
            modelName = provider.model
            providerName = provider.name
            providerBaseUrl = provider.baseUrl
            priceOf = pricesAt(provider)
            capabilities = directory.sees(provider)
            compaction = compactionSetup(provider, current, directory.price(provider), modelWindow = directory.compactionWindow(provider, current))
        }
        // The follow-up becomes the new leaf of the helper's own chat: its transcript only grows. Marked
        // running first, so Recovery marks it interrupted if Locus is killed mid-run.
        conversations.setHelperStatus(helperChat.id, SubagentStatus.RUNNING)
        // Continued: a report of its earlier run still saved isn't its answer any more, after a restart or later (#857).
        // Dropped before the follow-up is stored, so a restart never adds the old report as the follow-up's answer.
        parent?.dropReport(helperChat.id)
        conversations.append(Message(UUID.randomUUID().toString(), helperChat.id, Role.USER, request.parts, System.currentTimeMillis()))
        val saved = conversations.history(helperChat.id)
        // Once the helper compacted, its summary covers the fork prefix too: the view starts there.
        val compacted = saved.any { m -> m.parts.any { it is Part.Checkpoint } }
        val prefix = if (compacted) emptyList() else previous?.forkPrefix.orEmpty()
        val permissions = RunPolicy(tools, current, helperChat.projectId, settings::current)
        return PreparedChild(
            conversation = helperChat,
            history = prefix + modelContext(saved),
            model = model,
            modelName = modelName,
            providerName = providerName,
            providerBaseUrl = providerBaseUrl,
            capabilities = capabilities,
            tools = tools.forChat(helperChat),
            userPolicy = permissions::policy,
            userDenial = permissions::denial,
            userAsked = permissions::askedByChoice,
            store = conversations,
            forkPrefix = prefix,
            compaction = compaction,
            priceOf = priceOf,
            spill = tools.outputSpill,
            coldClearing = current.clearColdToolResults,
            leftOut = current.leftOut[helperChat.id],
        )
    }

    /** The prices of [provider]'s models by when a request was sent, from the catalogue as it is now. */
    private suspend fun pricesAt(provider: dev.locus.core.model.ProviderConfig): (String, Long) -> dev.locus.core.model.ModelPrice? {
        val catalog = directory.index()
        return { model, at -> catalog?.lookup(provider.baseUrl, provider.format, model, at)?.price }
    }

    /** What a saved helper's requests cost, each at its own model's price (unknown when its provider is gone). */
    private suspend fun spendOf(requests: List<BilledRequest>): dev.locus.core.agent.HelperSpend {
        val current = settings.current()
        return requests.fold(dev.locus.core.agent.HelperSpend()) { spend, r ->
            val provider = current.provider(r.providerId)?.takeIf { it.id == r.providerId }
            spend.plus(dev.locus.core.model.RequestCost.of(r.usage, r.model) { m -> provider?.let { p -> directory.price(p.copy(model = m ?: p.model), r.sentAt) } })
        }
    }

    private fun unattended(chatId: String) = parent?.unattended(chatId) == true

    /** A saved helper's provider and model, with its profile's effort (as [prepare] chose them). */
    private suspend fun savedProvider(helperChat: dev.locus.core.model.Conversation, request: ContinueRequest): dev.locus.core.model.ProviderConfig {
        val current = settings.current()
        val base = current.provider(helperChat.providerId) ?: throw ToolException("The helper's model provider was removed. Start a new helper.")
        val parentChat = conversations.get(request.parentConversationId)
        // On the chat's own provider, the chat's effort applies (as when it started); a separate helper provider keeps its own.
        var provider = if (parentChat != null && parentChat.providerId == base.id) chatProvider(base, parentChat) else base
        provider = provider.copy(model = helperChat.modelOverride ?: provider.model)
        if (!request.helper.fork) request.profile.effort?.wireValue(provider.format)?.let { provider = provider.copy(effort = it) }
        if (unattended(request.parentConversationId)) provider = provider.copy(fast = false)
        if (provider.format == ApiFormat.ON_DEVICE) {
            throw ToolException("Helpers need a cloud model, and this helper's model is on-device. Do the work yourself.")
        }
        access.missing(provider)?.let { throw ToolException(it) }
        return provider
    }

    /** The parent's transcript as the model sees it, with its open calls answered so the request is valid. */
    private suspend fun forkPrefix(request: ChildRequest): List<Message> {
        val history = LeftOut.view(modelContext(conversations.history(request.parentConversationId)), settings.current().leftOut[request.parentConversationId])
        val answered = history.flatMap { it.toolResults }.map { it.callId }.toSet()
        val open = history.flatMap { it.toolCalls }.filter { it.id !in answered }
        if (open.isEmpty()) return history
        val results = open.map { c ->
            Part.ToolResult(c.id, c.name, if (c.id == request.parentCallId) "You are the helper started by this call; your task follows." else "Not run in this fork.")
        }
        return history + Message(UUID.randomUUID().toString(), request.agentId, Role.TOOL, results, System.currentTimeMillis())
    }

    override suspend fun timeoutMs(): Long =
        dev.locus.core.model.HelperTimeLimit.normalized(settings.current().helperTimeoutMinutes) * 60_000L

    override suspend fun requestApproval(parentConversationId: String, request: ApprovalRequest): Boolean =
        parent?.requestApproval(parentConversationId, request) ?: false

    override suspend fun requestReply(parentConversationId: String, request: ApprovalRequest): dev.locus.core.agent.ApprovalReply =
        parent?.requestReply(parentConversationId, request) ?: dev.locus.core.agent.ApprovalReply(dev.locus.core.agent.ApprovalAnswer.DENY)

    override suspend fun finished(state: SubagentState, report: String) {
        conversations.setHelperStatus(state.agentId, state.status)
    }

    override suspend fun saveFullReport(state: SubagentState, report: String): String? = withContext(Dispatchers.IO) {
        val path = "helpers/${state.label.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')}-${state.agentId.takeLast(8)}.md"
        val file: File = workspace.resolve(path)
        val created = !file.exists()
        whileChatsExist(
            state,
            write = {
                // Never through a link a Linux program left at the name or on the way (Workspace.writeText).
                workspace.origins.mark(workspace.originKey(file), dev.locus.core.agent.FileOrigin.result("helper", local = false))
                workspace.writeText(file, "# ${state.label} report\n\n$report\n")
                path
            },
            // Only the file this call made: an earlier report of the same helper isn't this one's to remove.
            undo = { if (created) file.delete() },
        )
    }

    override suspend fun keepReport(state: SubagentState, report: String) {
        val parent = parent ?: return
        whileChatsExist(state, write = { parent.keepReport(state, report).takeIf { it } }, undo = { parent.dropReport(state.agentId) })
    }

    /**
     * Runs [write] (a helper's report file or saved report) only while the helper's chat and its parent's are there, and
     * undoes it with [undo] when either went meanwhile (#852): a chat deleted while its helper was ending keeps nothing
     * of it. Null when nothing was kept.
     */
    private suspend fun <T : Any> whileChatsExist(state: SubagentState, write: suspend () -> T?, undo: (T) -> Unit): T? {
        val written = if (chatsExist(state)) write() else null
        if (written != null && !chatsExist(state)) {
            undo(written)
            return null
        }
        return written
    }

    private suspend fun chatsExist(state: SubagentState): Boolean =
        conversations.get(state.agentId) != null && conversations.get(state.parentConversationId) != null

    override fun forgetReport(agentId: String) {
        parent?.dropReport(agentId)
    }

    override fun collected(callId: String, agentIds: List<String>) {
        parent?.collected(callId, agentIds)
    }

    override fun backgroundFinished(parentConversationId: String) {
        parent?.backgroundFinished(parentConversationId)
    }

    override fun notesUndelivered(state: SubagentState, notes: List<String>) {
        parent?.notesUndelivered(state.parentConversationId, state.label, notes)
    }

    // ---- For the chat -----------------------------------------------------------------------------

    /** The helper started by the parent's call [parentCallId]: live while it works, from its saved chat afterwards. */
    fun observeByCall(parentCallId: String): Flow<SubagentView?> =
        observeHelper(conversations.observeHelperByCall(parentCallId)) { it.parentCallId == parentCallId }

    /** Helper [agentId] (an `agent_send` row): live while it works, from its saved chat afterwards. */
    fun observeById(agentId: String): Flow<SubagentView?> =
        observeHelper(conversations.observe(agentId).map { row -> row?.takeIf { it.hidden && it.parentConversationId != null } }) { it.agentId == agentId }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeHelper(savedRow: Flow<dev.locus.core.model.Conversation?>, isIt: (SubagentState) -> Boolean): Flow<SubagentView?> {
        val live = engine.states.map { all -> all.values.firstOrNull(isIt) }.distinctUntilChanged()
        // Each step touches the helper's chat row (its last activity): only a change the row shows counts it again.
        val shown = savedRow.distinctUntilChanged { a, b ->
            a?.id == b?.id && a?.title == b?.title && a?.agentType == b?.agentType && a?.modelOverride == b?.modelOverride &&
                a?.providerId == b?.providerId && a?.agentStatus == b?.agentStatus
        }
        val saved = shown.flatMapLatest { row ->
            if (row == null) {
                flowOf(null)
            } else {
                // Counted from its rows' roles and usage only: the row needs no message's content (#719).
                combine(conversations.observeUsageTally(row.id), settings.settings) { tally, s ->
                    val provider = s.providers.firstOrNull { it.id == row.providerId }
                    val status = row.agentStatus ?: SubagentStatus.INTERRUPTED
                    // After a restart only the status is saved: stopped early with steps taken means it handed back what it had.
                    val worked = tally.steps > 0
                    SubagentView(
                        agentId = row.id,
                        label = row.title,
                        type = row.agentType.orEmpty(),
                        model = row.modelOverride ?: provider?.model.orEmpty(),
                        providerName = provider?.name.orEmpty(),
                        providerBaseUrl = provider?.baseUrl.orEmpty(),
                        status = status,
                        steps = tally.steps,
                        currentTool = null,
                        tokens = tally.tokens,
                        waitingApproval = false,
                        background = false,
                        stop = if (status == SubagentStatus.CANCELLED) dev.locus.core.model.HelperStop.CANCELLED else null,
                        partial = worked && (status == SubagentStatus.PARTIAL || status == SubagentStatus.CANCELLED),
                        spend = spendOf(tally.requests),
                    )
                }
            }
        }
        return combine(live, saved) { l, s ->
            l?.let {
                SubagentView(
                    it.agentId, it.label, it.type, it.model, it.providerName, it.providerBaseUrl, it.status, it.steps, it.currentTool, it.tokens,
                    it.waitingApproval, it.background, it.pendingNotes, it.stop, it.partial, it.spend, it.waitingNetwork,
                )
            } ?: s
        }.distinctUntilChanged()
    }

    /** A helper's chat, read-only. */
    fun observeTranscript(agentId: String): Flow<List<Message>> = conversations.observeMessages(agentId)

    /** The user's Stop on a helper row. */
    fun stop(agentId: String) = engine.stop(agentId)

    /** Steer: the user's [note] for working helper [agentId], read at its next step boundary. False when it isn't working. */
    fun steer(agentId: String, note: String): Boolean = engine.steer(agentId, note)

    /** How many helpers work for [parentConversationId] now. */
    fun activeFor(parentConversationId: String): Int = engine.activeFor(parentConversationId)

    private companion object {
        /** How a forked helper's first message starts; also how [helper] tells a fork from its saved chat. */
        const val FORK_INTRO = "[From the main agent, not the user] You are now a forked helper"
    }
}

/**
 * Whether a model with [caps] can run a helper: helpers always call tools. Unknown counts as yes, like
 * everywhere else (docs/design/model-capabilities.md); only a model known to lack tool calling is refused.
 */
internal fun servesHelper(caps: dev.locus.core.llm.ModelCapabilities): Boolean =
    caps.fit(dev.locus.core.llm.ModelRequirements(tools = true)).usable
