package dev.locus.feature.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.agent.originOf
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.search.ChatSearchHit
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.model.ModelRef
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Conversation
import dev.locus.core.model.effectiveModel
import dev.locus.core.model.overrideFor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ConversationRow(
    val conversation: Conversation,
    val running: Boolean,
    val needsApproval: Boolean,
    val providerName: String = "",
    val providerUrl: String = "",
    val onDevice: Boolean = false,
    val interrupted: Boolean = false,
    /** The model id this chat uses (its override, else its provider's), for the model-family logo. */
    val model: String = "",
    /** A locked chat (docs/design/app-lock.md). */
    val locked: Boolean = false,
    /**
     * A locked chat this session hasn't unlocked: its title is blanked here and the screen says
     * "Locked chat"; it has no search hit, and renaming it waits for the unlock.
     */
    val redacted: Boolean = false,
    /** What the user typed in this chat and hasn't sent (#319); null when nothing. */
    val draft: String? = null,
    /** The coding agent of an external-agent chat (docs/design/unified-agent-chats.md); null for Locus's own chats. */
    val agent: RowAgent? = null,
    /** Its notifications come without a sound or a pop-up (docs/design/needs-you.md, "A muted chat"). */
    val muted: Boolean = false,
) {
    /** An imported archive never notifies, so it has nothing to mute. */
    val canMute: Boolean get() = imported == null

    /** A read-only chat imported from ChatGPT or Claude (docs/design/import-chats.md); null for Locus's own. */
    val imported: dev.locus.core.model.ChatImportSource? get() = dev.locus.core.model.ImportedChats.sourceOf(conversation.id)
}

/** An agent chat's agent in a list: its id (for the logo) and name, shown where a Locus chat shows its provider. */
data class RowAgent(val id: String, val name: String)

/** [agentId]'s name for a row: the catalog's or the user's custom agent's, else the id itself (an agent since removed). */
internal fun rowAgent(agentId: String, custom: List<dev.locus.core.model.CustomAgent>): RowAgent =
    RowAgent(agentId, dev.locus.core.data.acp.AgentCatalog.find(agentId, custom)?.name ?: agentId)

/**
 * The list's run states: Locus's runs ([rowRuns]) and, for agent chats, their agents' ([ExternalAgents.activity]):
 * working shows as running, a question or a waiting sign-in as needing the user.
 */
internal fun withAgentRuns(own: Flow<Map<String, RowRun>>, agents: Flow<Map<String, dev.locus.core.data.acp.ExternalActivity>>): Flow<Map<String, RowRun>> =
    combine(own, agents) { runs, active -> runs + active.mapValues { (_, a) -> RowRun(a.working, a.asking, interrupted = false) } }.distinctUntilChanged()

/**
 * [row] as the list may show it under [lock]: a locked chat this session hasn't unlocked keeps its
 * place and its state, but its title is blanked, so nothing on screen can show it by mistake. Pure.
 */
internal fun redactedRow(row: ConversationRow, lock: dev.locus.core.model.AppLockStatus): ConversationRow {
    val id = row.conversation.id
    val redact = lock.redactInApp(id)
    return row.copy(
        locked = lock.isLockedChat(id),
        redacted = redact,
        conversation = if (redact) row.conversation.copy(title = "") else row.conversation,
        draft = if (redact) null else row.draft,
    )
}

/** Search hits without the locked chats this session hasn't unlocked: not even that one matched shows. Pure. */
internal fun visibleHits(hits: List<ChatSearchHit>, lock: dev.locus.core.model.AppLockStatus): List<ChatSearchHit> =
    hits.filterNot { lock.redactInApp(it.conversation.id) }

/**
 * The parts of a run's state the home list needs. Not the tool in use: that changes at every tool call
 * of every chat, and would rebuild every row each time ([ConversationsViewModel.activeTools] carries it for its tile).
 */
internal data class RowRun(val running: Boolean, val approval: Boolean, val interrupted: Boolean)

/** [RowRun]s by chat id, emitted only when one of them changes (not on streamed text or tool calls). */
internal fun rowRuns(states: Flow<Map<String, RunState>>): Flow<Map<String, RowRun>> =
    states.map { all -> all.mapValues { (_, r) -> RowRun(r.running, r.pendingApproval != null, r.interrupted) } }.distinctUntilChanged()

/** The tool each running chat is using right now, by chat id. */
internal fun activeToolsOf(states: Flow<Map<String, RunState>>): Flow<Map<String, String>> =
    states.map { all -> all.mapNotNull { (id, r) -> r.activeTool?.let { id to it } }.toMap() }.distinctUntilChanged()

/**
 * What a chat search depends on in the chat list: which chats there are, their titles, and when each
 * last changed (a new message moves it). Room re-emits the whole list on any write to the table (a
 * helper chat's progress, a model switch), which needn't run the search again.
 */
internal fun searchInputs(chats: Flow<List<Conversation>>): Flow<List<Triple<String, String, Long>>> =
    chats.map { list -> list.map { Triple(it.id, it.title, it.updatedAt) } }.distinctUntilChanged()

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

/**
 * A project on home: how many chats it has, when it was last active (its newest chat, or the
 * project itself when that's newer: just made or edited), and how many of its chats are working or
 * waiting for an approval right now.
 */
data class HomeProject(
    val project: dev.locus.core.model.Project,
    val chats: Int,
    val lastActive: Long,
    val running: Int = 0,
    val approvals: Int = 0,
)

/**
 * Home's projects in the order a person most likely wants them next: those with a chat waiting for an
 * approval, then those with a chat working, then by last activity, newest first. [chats] are the chats
 * home lists (no empty ones); [running] and [approvals] are chat ids.
 */
internal fun homeProjects(
    projects: List<dev.locus.core.model.Project>,
    chats: List<Conversation>,
    running: Set<String>,
    approvals: Set<String>,
): List<HomeProject> {
    val byProject = chats.filter { it.projectId != null }.groupBy { it.projectId }
    return projects.map { p ->
        val mine = byProject[p.id].orEmpty()
        HomeProject(
            project = p,
            chats = mine.size,
            lastActive = maxOf(p.updatedAt, mine.maxOfOrNull { it.updatedAt } ?: 0L),
            running = mine.count { it.id in running && it.id !in approvals },
            approvals = mine.count { it.id in approvals },
        )
    }.sortedWith(
        compareByDescending<HomeProject> { it.approvals > 0 }
            .thenByDescending { it.running > 0 }
            .thenByDescending { it.lastActive },
    )
}

/**
 * The default model, shown in the home status line and the ask bar. [name] is the model sheet's name for it
 * ([modelDisplayName]); null to humanise the id ([dev.locus.core.model.ModelNames.display]).
 */
data class DefaultModel(val providerName: String, val providerUrl: String, val model: String, val onDevice: Boolean, val name: String? = null)

/** Small facts for the home shortcuts, so each one says something about its state. */
data class HomeCounts(
    val memories: Int = 0,
    val skills: Int = 0,
    val toReview: Int = 0,
    val tasksActive: Int = 0,
    val tasksTotal: Int = 0,
    val recentFiles: List<dev.locus.core.data.repository.WorkspaceEntry> = emptyList(),
    /** The most recent scheduled-task answer from the last day, shown on home. */
    val latestResult: TaskResult? = null,
)

/** The home composer's state. */
internal data class HomeComposer(
    val settings: ComposerSettings = ComposerSettings(),
    val attachments: List<dev.locus.core.model.Part.Attachment> = emptyList(),
)

data class TaskResult(val title: String, val summary: String, val at: Long, val chatId: String? = null)

sealed interface ConversationsUiState {
    data object Loading : ConversationsUiState
    data class Ready(
        val rows: List<ConversationRow>,
        val hasProvider: Boolean,
        val defaultModel: DefaultModel? = null,
        val counts: HomeCounts = HomeCounts(),
        /** Set while searching; [rows] then holds only the matching chats, in result order (newest match first). */
        val query: String? = null,
        /** While searching: what matched in each chat of [rows], by chat id. */
        val hits: Map<String, ChatSearchHit> = emptyMap(),
        /** The results for [query] haven't arrived yet. */
        val searchPending: Boolean = false,
        /**
         * Steps Quick start skipped that are still to do, in order (docs/design/onboarding-quick-start.md).
         * Home shows the first as a setup card; empty for everyone who didn't use Quick start.
         */
        val setup: List<dev.locus.core.model.SetupItem> = emptyList(),
        /** The phone has a screen lock, so a chat can be locked (docs/design/app-lock.md). */
        val chatLockAvailable: Boolean = false,
        /**
         * Home has no chats and the import card wasn't dismissed: it offers "Bring your ChatGPT or Claude
         * chats" (docs/design/import-chats.md). Gone once chats are imported.
         */
        val offerImport: Boolean = false,
        /** There are enough chats to lose that Home may remind the user to back up ([worthBackingUp]). */
        val worthBackup: Boolean = false,
    ) : ConversationsUiState
}

@HiltViewModel
class ConversationsViewModel @Inject constructor(
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val directory: ModelDirectory,
    private val runner: AgentRunner,
    library: LibraryRepository,
    tasks: TaskRepository,
    private val workspace: dev.locus.core.data.repository.WorkspaceRepository,
    /** Projects for the home strip and the All chats filter; null in tests that don't need them. */
    projectRepository: dev.locus.core.data.repository.ProjectRepository? = null,
    /** Quick start's deferred steps, shown as a setup card; null in tests that don't need them. */
    private val checklist: dev.locus.core.data.setup.SetupChecklist? = null,
    /** Lock Locus and locked chats; null in tests that don't need it (nothing is locked then). */
    private val appLock: dev.locus.core.data.lock.AppLock? = null,
    /** Needs you (docs/design/needs-you.md); null in tests that don't need it (the section is then empty). */
    private val needsYou: dev.locus.core.data.needsyou.NeedsYou? = null,
    /** The agent's browser, whose tabs and state for a deleted chat go with it (#338); null in tests that don't need it. */
    private val browser: dev.locus.core.browser.AgentBrowser? = null,
    /** Each chat's unsent composer text, shown as "Draft:" in its row (#319); null in tests that don't need it. */
    private val drafts: dev.locus.core.data.repository.ChatDrafts? = null,
    /**
     * Coding agents (docs/design/unified-agent-chats.md): whether an agent chat's agent works or asks, and deleting
     * one (which stops its agent). Null in tests that don't need it (agent chats then show idle and delete as rows).
     */
    private val external: dev.locus.core.data.acp.ExternalAgents? = null,
    /** Deleted chats' finished and tap-to-continue notifications, taken down with them; null in tests that don't need it. */
    private val notices: dev.locus.core.data.attention.ChatNotices? = null,
    /** The workspace, where a selection's export can be saved; null in tests that don't need it (Save is then not offered). */
    private val files: dev.locus.core.agent.tools.Workspace? = null,
    /**
     * Where this model's own staged deletes run when no [stagedDeletes] is given (tests), so a cleared model neither commits
     * nor cancels one; null in tests that don't need it (the model's scope is used, and a cleared model commits nothing).
     */
    @dev.locus.core.data.di.ApplicationScope private val appScope: kotlinx.coroutines.CoroutineScope? = null,
    /** Copies waiting in cache/exports for the app they were shared to, cleared when a chat goes; null in tests that don't need it. */
    private val shareCopies: dev.locus.core.data.export.ShareCopies? = null,
    /**
     * The undoable deletes every chat list shares for the life of the process (#712); null in tests that don't need
     * them shared, where this model makes its own from the parts above.
     */
    stagedDeletes: StagedChatDeletes? = null,
    /** Model retirements' clock, for the model sheet's labels (docs/design/model-retirements.md); null: the wall clock. */
    private val retirementNotices: dev.locus.core.data.repository.RetirementNotices? = null,
    /** Quotes waiting in a chat's composer, part of its draft (docs/design/quote-reply.md); null in tests that don't need them. */
    private val quoteDrafts: dev.locus.core.data.repository.QuoteDrafts? = null,
    /** Whether the backup reminder may still show (docs/design/backup.md); null in tests that don't need it (it never does). */
    private val backupReminder: dev.locus.core.data.backup.BackupReminder? = null,
) : ViewModel() {
    /** Approvals, questions and budget pauses waiting now, proposals, and unread results, for home's Needs you. */
    val needsYouFeed: StateFlow<dev.locus.core.data.needsyou.NeedsYouFeed> =
        (needsYou?.feed ?: kotlinx.coroutines.flow.flowOf(dev.locus.core.data.needsyou.NeedsYouFeed()))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), dev.locus.core.data.needsyou.NeedsYouFeed())

    /** What a tap on a proposal did, for the screen's one feedback line. */
    private val _needsYouEvents = kotlinx.coroutines.flow.MutableSharedFlow<Pair<dev.locus.core.designsystem.UiText, dev.locus.core.designsystem.Tone>>(extraBufferCapacity = 4)
    internal val needsYouEvents: kotlinx.coroutines.flow.SharedFlow<Pair<dev.locus.core.designsystem.UiText, dev.locus.core.designsystem.Tone>> = _needsYouEvents

    /** Approve on a proposal's card: it runs once, and the screen says how it went. */
    fun approveProposal(id: String) {
        val n = needsYou ?: return
        viewModelScope.launch { _needsYouEvents.emit(approvalMessage(n.approve(id))) }
    }

    fun declineProposal(id: String) {
        val n = needsYou ?: return
        viewModelScope.launch {
            val message = if (n.decline(id)) dev.locus.core.designsystem.UiText.Res(R.string.chat_needs_you_declined) else dev.locus.core.designsystem.UiText.Res(R.string.chat_needs_you_gone)
            _needsYouEvents.emit(message to dev.locus.core.designsystem.Tone.Neutral)
        }
    }

    fun dismissProposal(id: String) {
        val n = needsYou ?: return
        viewModelScope.launch { n.dismiss(id) }
    }

    /** A live approval answered from home, exactly as in its chat. */
    fun answerApproval(key: String, answer: dev.locus.core.agent.ApprovalAnswer) {
        needsYou?.answer(key, answer) ?: runner.answer(key, answer)
    }

    fun markResultRead(taskId: String) {
        val n = needsYou ?: return
        viewModelScope.launch { n.markRead(taskId) }
    }

    fun markAllResultsRead() {
        val n = needsYou ?: return
        viewModelScope.launch { n.markAllRead() }
    }

    init {
        // A deferred step set up anywhere (Settings, the Workspace, the agent) is cleared for good, so its
        // card doesn't come back if, say, the machine is later removed.
        checklist?.let { c -> viewModelScope.launch { c.settled.collect { c.clear(it) } } }
        // Chats were imported (from the card, onboarding or Settings): the import card is done for good,
        // even if those chats are deleted later.
        viewModelScope.launch {
            conversations.all.first { list -> list.any { dev.locus.core.model.ImportedChats.isImported(it.id) } }
            settings.closeImportOffer()
        }
    }

    /** The import card's close button: it doesn't come back. */
    fun dismissImportOffer() {
        viewModelScope.launch { settings.closeImportOffer() }
    }

    /** The close button on a setup card: that step's card doesn't come back. */
    fun dismissSetup(item: dev.locus.core.model.SetupItem) {
        val c = checklist ?: return
        viewModelScope.launch { c.clear(setOf(item)) }
    }

    /** Only what the list shows of each run, so streamed text doesn't rebuild every row; agent chats' agents too. */
    private val runs = withAgentRuns(rowRuns(runner.states), external?.activity ?: kotlinx.coroutines.flow.flowOf(emptyMap()))

    /** The tool each running chat is using, for its tile's line only (see [RowRun]). */
    val activeTools: StateFlow<Map<String, String>> = activeToolsOf(runner.states)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /**
     * Undoable deletes (docs/design/chat-selection.md): staged chats are hidden from every list here, still in the
     * database until their window ends or the screen's message goes. Shared by every chat list for the process
     * ([StagedChatDeletes]), so a chat list made after this one was cleared (Back finished the activity) still hides
     * them and offers their Undo again.
     */
    private val staged = stagedDeletes ?: StagedChatDeletes(
        appScope ?: viewModelScope, conversations, runner,
        dev.locus.core.data.repository.ChatDeleter(conversations, runner, browser, drafts, external, appLock, shareCopies, quoteDrafts),
        drafts, external, notices, quotes = quoteDrafts,
    )

    /** A committed delete that kept chats (they started working, or were opened) or failed some, for the screen's message. */
    internal val deleteOutcomes: kotlinx.coroutines.flow.SharedFlow<DeleteOutcome> = staged.outcomes

    /**
     * The user's chats with agent chats ([ConversationRepository.listed]), only when they changed: Room re-emits equal
     * lists on unrelated writes (helper chats). Staged deletes are left out. Read through [StagedChatDeletes.listed], the
     * one query every chat list shares, running only while one is collecting.
     */
    private val chats = combine(staged.listed.distinctUntilChanged(), staged.hidden) { list, hidden ->
        if (hidden.isEmpty()) list else list.filter { it.id !in hidden }
    }.distinctUntilChanged()

    /** Listed chats nobody wrote in yet: home hides them. */
    private val empties = conversations.listedEmptyIds.distinctUntilChanged()

    /**
     * Every project with its chat count, last activity and live state, the ones that need the user
     * first, then most recently active ([homeProjects]). From the chats already loaded for the list.
     */
    val projects: StateFlow<List<HomeProject>> = combine(
        projectRepository?.all ?: kotlinx.coroutines.flow.flowOf(emptyList()),
        chats,
        empties,
        runs,
    ) { list, chats, empty, states ->
        val running = states.filterValues { it.running }.keys
        val approvals = states.filterValues { it.approval }.keys
        // The same chats home lists: none left empty, unless a run just started in one.
        homeProjects(list, chats.filter { it.id !in empty || it.id in running || it.id in approvals }, running, approvals)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** What the home composer has chosen for the next chat; reset once that chat starts. */
    private data class Draft(
        val providerId: String? = null,
        val model: String? = null,
        val effort: dev.locus.core.model.Effort? = null,
        val planMode: Boolean = false,
        val disabledTools: Set<String> = emptySet(),
        val attachments: List<dev.locus.core.model.Part.Attachment> = emptyList(),
        /** Start it as a temporary chat (docs/design/temporary-chats.md). */
        val temporary: Boolean = false,
        /** A coding agent picked instead of a model: the message starts a chat with it (docs/design/unified-agent-chats.md). */
        val agentId: String? = null,
        /** Where [agentId] runs: the phone, or a machine's folder. */
        val place: dev.locus.core.data.acp.AgentPlace = dev.locus.core.data.acp.AgentPlace.PHONE,
    )

    private val draft = MutableStateFlow(Draft())

    /** The model sheet's coding agents for the chat home starts (outside projects); none without [external]. */
    private val agentStates = external?.let { ext ->
        combine(ext.agents, ext.statuses, ext.chats, ext.machines.states, ext.install) { specs, statuses, chats, states, install ->
            AgentsKnown(specs, statuses, chats, states) to install
        }
    } ?: kotlinx.coroutines.flow.flowOf(null)

    /** The home composer: the same controls as a chat's, applied to the chat the message starts. */
    internal val composer: StateFlow<HomeComposer> = combine(
        draft, settings.settings, combine(directory.lists, directory.catalog, ::Pair), library.libraryAtOnce, agentStates,
    ) { d, s, (m, catalog), lib, agentState ->
        val base = s.provider(d.providerId ?: s.defaultProviderId) ?: s.providers.firstOrNull()
        // Resolved against the provider as it is now, the same way the chat will resolve it.
        val model = base?.effectiveModel(base.overrideFor(d.model)).orEmpty()
        HomeComposer(
            settings = ComposerSettings(
                listenInAppLanguage = s.voice.listenInAppLanguage,
                provider = base?.let(::chatProvider)?.copy(model = model),
                providers = s.providers.map(::chatProvider),
                controls = ChatControls(
                    model = model,
                    modelName = modelDisplayName(base?.let(::chatProvider), model, m, catalog.takeIf { s.modelCatalog }),
                    modelOverridden = base != null && model != base.model,
                    effort = d.effort ?: base?.let { dev.locus.core.model.Effort.ofProvider(it.effort, it.format, it.baseUrl, model) } ?: dev.locus.core.model.Effort.HIGH,
                    effortOverridden = d.effort != null,
                    planMode = d.planMode,
                    disabledTools = d.disabledTools,
                    defaultBudget = s.taskBudget,
                    costNote = costNote(s, base, model, catalog.takeIf { s.modelCatalog }),
                    // The chat this starts follows the model picked: one known not to call tools starts it without them.
                    chatOnly = base != null && model.isNotBlank() &&
                        capabilitiesOf(chatProvider(base), model, m, catalog.takeIf { s.modelCatalog }).tools == dev.locus.core.llm.Support.NO,
                    temporary = d.temporary,
                    auto = s.reviewerMode == dev.locus.core.model.ReviewerMode.AUTO,
                ),
                temporaryExplained = s.temporaryChatExplained,
                connectors = lib.connectors.filterNot { it.draft }.map { ChatConnector(it.connector.id, it.connector.shownName, it.connector.kind == "mcp") },
                picker = ModelPickerData(
                    m, s.favoriteModels, s.recentModels, s.modelCatalog, catalog.takeIf { s.modelCatalog },
                    yours = pickerChoices(s, m), defaultProviderId = s.defaultProviderId,
                    retirementsAt = (retirementNotices?.now() ?: java.time.Instant.now()).truncatedTo(java.time.temporal.ChronoUnit.DAYS),
                ),
                home = true,
                agents = agentState?.let { (known, install) ->
                    known.picker(s, project = null, install).copy(chosen = d.agentId, chosenPlace = d.place.takeIf { d.agentId != null }, home = true)
                },
            ),
            attachments = d.attachments,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeComposer())

    /**
     * When Telegram remote mode switches itself off, or null while it's off. Home shows it while it's on:
     * it keeps a connection open, which uses battery. The screen ticks against the time.
     */
    val remoteModeUntil: StateFlow<Long?> = settings.settings.map { it.telegramRemote.switchesOffAt }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Synchronous on purpose: a pick followed at once by Send must start the chat with that pick (it
     * used to land after a settings read, so it could miss this chat and leak into the next one).
     * Whether it equals the provider's default is decided when the draft is used.
     */
    fun setModel(providerId: String, model: String?) {
        draft.value = draft.value.copy(providerId = providerId, model = model?.trim()?.takeIf { it.isNotEmpty() }, agentId = null)
    }

    /** The next message starts a chat with coding agent [agentId] in [place] (picked in the model sheet or with its `/` word). */
    fun setAgent(agentId: String, place: dev.locus.core.data.acp.AgentPlace = dev.locus.core.data.acp.AgentPlace.PHONE) {
        if (!draft.value.temporary) draft.value = draft.value.copy(agentId = agentId, place = place)
    }

    /** What the model sheet's agent card and the `/` words do on home; [links] are the app's. */
    internal fun agentActions(links: AgentPickActions): AgentPickActions? = external?.let { ext ->
        AgentPickActions(
            pick = ::setAgent,
            install = ext::install,
            cancelInstall = ext::cancelInstall,
            dismissInstall = ext::dismissInstall,
            explained = { viewModelScope.launch { if (!settings.current().externalAgentsExplained) settings.setExternalAgentsExplained() } },
            refresh = { ext.refreshIfStale() },
            openAgents = links.openAgents,
            openLinux = links.openLinux,
            openTerminal = links.openTerminal,
        )
    }

    fun setEffort(effort: dev.locus.core.model.Effort?) { draft.value = draft.value.copy(effort = effort) }

    fun setPlanMode(on: Boolean) { draft.value = draft.value.copy(planMode = on) }

    /** The next chat starts temporary (or not); fixed once it's created. */
    fun setTemporary(on: Boolean) { draft.value = draft.value.copy(temporary = on, agentId = draft.value.agentId.takeUnless { on }) }

    /** The temporary-chat explanation was seen: turning it on later doesn't show it by itself. */
    fun temporaryExplained() {
        viewModelScope.launch { if (!settings.current().temporaryChatExplained) settings.setTemporaryChatExplained() }
    }

    /** The next chat's own task budget (kept with its tool switches); null uses the default. */
    fun setBudget(budget: dev.locus.core.model.TaskBudget?) {
        draft.value = draft.value.copy(disabledTools = dev.locus.core.model.TaskBudget.withOverride(draft.value.disabledTools, budget))
    }

    /** Auto on or off, for every chat. */
    fun setAuto(on: Boolean) { viewModelScope.launch { settings.setAuto(on) } }

    fun setMode(mode: dev.locus.core.model.ChatMode) {
        draft.value = draft.value.copy(disabledTools = dev.locus.core.model.ChatMode.withMode(draft.value.disabledTools, mode))
    }

    fun setToolEnabled(key: String, enabled: Boolean) {
        val current = draft.value.disabledTools
        draft.value = draft.value.copy(disabledTools = if (enabled) current - key else current + key)
    }

    /** Copies [uris] in as attachments (picked, shot or pasted); completes with how many couldn't be read. */
    fun attach(uris: List<android.net.Uri>): kotlinx.coroutines.Deferred<Int> = viewModelScope.async {
        val (added, failed) = importEach(uris, workspace::discardImported) { workspace.importAttachment(it) }
        draft.value = draft.value.copy(attachments = draft.value.attachments + added)
        failed
    }

    fun removeAttachment(a: dev.locus.core.model.Part.Attachment) {
        draft.value = draft.value.copy(attachments = draft.value.attachments - a)
    }

    /** The model sheet opened: list every provider's models (shared, cached) and the catalogue if on. */
    fun prepareModels() = directory.prepare()

    fun toggleFavorite(ref: ModelRef) = viewModelScope.launch { settings.toggleFavoriteModel(ref) }

    /** Adds or removes one of [providerId]'s models in "your models", or lists them all (docs/design/model-picker.md). */
    fun changePickerModels(providerId: String, change: dev.locus.core.model.PickerChange) = viewModelScope.launch {
        settings.changePickerModels(providerId, (directory.lists.value[providerId] as? dev.locus.core.data.repository.ModelList.Loaded)?.ids, change)
    }

    /** Retry after [providerId]'s list failed to load. */
    fun reloadModels(providerId: String) = directory.reload(providerId)

    /** New chats start on [providerId] (its default model). */
    fun setDefaultProvider(providerId: String) = viewModelScope.launch { settings.setDefaultProvider(providerId) }

    /** Re-read after a chat was written in (that's when the agent writes files), at most once a second. */
    private val recentFiles = recentFilesOn(chats) { workspace.recent(3) }

    /** The library's part follows when it's read (it needs the vault): Home doesn't wait for it, and only numbers and a dot change. */
    private val counts = combine(library.libraryAtOnce, tasks.tasks, recentFiles) { lib, list, files ->
        HomeCounts(
            memories = lib.memory.size,
            skills = lib.skills.count { !it.draft },
            toReview = lib.skills.count { it.draft } + lib.connectors.count { it.draft },
            tasksActive = list.count { it.enabled },
            tasksTotal = list.size,
            recentFiles = files,
            // A run with no news doesn't push a real result out of the card.
            latestResult = list.filter { it.lastRunAt != null && !it.lastSummary.isNullOrBlank() && !it.lastNoNews }
                .maxByOrNull { it.lastRunAt!! }
                ?.takeIf { System.currentTimeMillis() - it.lastRunAt!! < 24 * 60 * 60 * 1000L }
                ?.let { TaskResult(it.title, it.lastSummary!!.trim(), it.lastRunAt!!, it.lastConversationId) },
        )
    }

    private val query = MutableStateFlow<String?>(null)

    /** The query whose whole result [matches] gave last; null after a first part, or none. */
    private var wholeFor: String? = null

    /**
     * Chats matching the query (title or message text), from the full-text index. Debounced while typing;
     * the index itself is only written when messages are, so it re-runs only when a chat's title or last
     * activity changes, or chats come and go ([searchInputs]). A new query shows Locus's own hits while coding agents'
     * transcripts are read; a re-run keeps the whole result up until its own is whole.
     */
    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    private val matches = combine(query, searchInputs(chats)) { q, _ -> q } // re-run as new messages arrive
        .debounce { if (it.isNullOrBlank()) 0L else 200L }
        .transformLatest { q ->
            if (q.isNullOrBlank()) {
                wholeFor = null
                emit(null)
            } else {
                val hits = conversations.searchListed(q) { ready ->
                    if (wholeFor != q) {
                        wholeFor = null
                        emit(q to ready)
                    }
                }
                wholeFor = q
                emit(q to hits)
            }
        }

    /**
     * The default model's name for the ready line, in its own flow: the model lists and catalogue change on
     * every list load, and only this name depends on them, so the whole Ready state isn't rebuilt for them.
     */
    private val defaultModelName: Flow<String?> =
        combine(settings.settings, directory.lists, directory.catalog) { s, lists, catalog ->
            val default = s.provider(s.defaultProviderId) ?: s.providers.firstOrNull()
            default?.let { modelDisplayName(chatProvider(it), it.model, lists, catalog.takeIf { s.modelCatalog }) }
        }.distinctUntilChanged()

    val uiState: StateFlow<ConversationsUiState> = combine(
        // Chats with no messages (a "New chat" opened and left) are hidden, unless a run just started in one.
        combine(chats, empties, matches, query) { list, empty, ids, q -> Quad(list, empty, ids, q) },
        // A chat holding only quotes holds a draft too: "" here ([draftTexts]).
        combine(runs, draftTexts(drafts, quoteDrafts), conversations.agentOfChat, ::Triple),
        combine(settings.settings, defaultModelName, ::Pair),
        combine(
            counts,
            checklist?.pending ?: kotlinx.coroutines.flow.flowOf(emptyList()),
            appLock?.status ?: kotlinx.coroutines.flow.flowOf(null),
            ::Triple,
        ),
    ) { (everything, empty, ids, q), (states, unsent, agents), (s, defaultName), (counts, setup, lockStatus) ->
        val lock = lockStatus ?: dev.locus.core.model.AppLockStatus()
        // An empty chat holding a draft (one moved to a new chat, docs/design/move-draft.md) is listed with it.
        val all = everything.filter { it.id !in empty || states[it.id]?.running == true || states[it.id]?.approval == true || it.id in unsent }
        val default = s.provider(s.defaultProviderId) ?: s.providers.firstOrNull()
        // Until the matches for the current query arrive, show none rather than every chat.
        val pending = !q.isNullOrBlank() && (ids == null || ids.first != q)
        val hits = if (q.isNullOrBlank() || pending || ids == null) emptyList() else visibleHits(ids.second, lock)
        val list = when {
            q.isNullOrBlank() -> all
            else -> all.associateBy { it.id }.let { byId -> hits.mapNotNull { byId[it.conversation.id] } }
        }
        ConversationsUiState.Ready(
            query = q,
            rows = list.map { c ->
                val state = states[c.id]
                val provider = s.provider(c.providerId)
                val imported = dev.locus.core.model.ImportedChats.sourceOf(c.id)
                val agentId = if (c.external) agents[c.id].orEmpty() else null
                redactedRow(
                    if (agentId != null) {
                        // An agent chat: the agent's logo and name where a Locus chat shows its provider.
                        ConversationRow(c, state?.running == true, state?.approval == true, draft = unsent[c.id], agent = rowAgent(agentId, s.customAgents))
                    } else if (imported != null) {
                        // An archive has no provider: its badge is where it came from (that family's logo).
                        ConversationRow(c, running = false, needsApproval = false, providerName = imported.displayName, model = importedLogoHint(imported))
                    } else ConversationRow(
                        c, state?.running == true, state?.approval == true,
                        provider?.name.orEmpty(), provider?.baseUrl.orEmpty(), provider?.format == ApiFormat.ON_DEVICE,
                        interrupted = state?.interrupted == true && state.running != true,
                        model = provider?.effectiveModel(c.modelOverride) ?: c.modelOverride.orEmpty(),
                        draft = unsent[c.id],
                    ),
                    lock,
                ).copy(muted = c.id in s.mutedChats)
            },
            hits = hits.associateBy { it.conversation.id },
            searchPending = pending,
            hasProvider = s.providers.isNotEmpty(),
            defaultModel = default?.let { DefaultModel(it.name, it.baseUrl, it.model, it.format == ApiFormat.ON_DEVICE, defaultName) },
            counts = counts,
            setup = setup,
            chatLockAvailable = lock.available,
            // Not while searching: an empty result isn't an empty Home.
            offerImport = !s.importOfferClosed && q.isNullOrBlank() && all.isEmpty(),
            worthBackup = worthBackingUp(all, System.currentTimeMillis()),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ConversationsUiState.Loading)

    /**
     * Home's backup reminder (docs/design/backup.md). Apart from [uiState], so the list never waits for it, and whether a
     * backup was made is only looked up once there are chats worth one.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val offerBackup: StateFlow<Boolean> = uiState.map { (it as? ConversationsUiState.Ready)?.worthBackup == true }.distinctUntilChanged()
        .flatMapLatest { worth -> backupReminder?.open?.takeIf { worth } ?: kotlinx.coroutines.flow.flowOf(false) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** The backup reminder's close button: it doesn't come back. */
    fun dismissBackupOffer() {
        viewModelScope.launch { backupReminder?.close() }
    }

    fun newConversation(onCreated: (String) -> Unit) {
        viewModelScope.launch {
            val providerId = settings.current().defaultProviderId
            onCreated(conversations.create(providerId).id)
        }
    }

    /**
     * Starts a chat straight from the home composer: creates it with the composer's model, thinking,
     * plan mode and tools, sends the message (and attachments), opens it. The composer then resets.
     */
    fun start(text: String, onCreated: (String) -> Unit) {
        val d = draft.value
        val ext = external
        val agent = d.agentId
        // No provider and no agent: there's nothing to send it to, so the draft stays (#551).
        val nowhere = (ext == null || agent == null) && (uiState.value as? ConversationsUiState.Ready)?.hasProvider == false
        if ((text.isBlank() && d.attachments.isEmpty()) || nowhere) return
        draft.value = Draft()
        if (ext != null && agent != null) {
            // A coding agent: its own chat, with the message (and what's attached) as its first.
            viewModelScope.launch {
                // The agent or its machine was removed since it was picked: what was typed goes to a chat of Locus's own, unsent.
                val id = dev.locus.feature.chat.agents.createdOrNull({ }) { ext.startWith(agent, text, d.attachments, d.place) } ?: keepUnsent(text, d.attachments)
                onCreated(id)
            }
            return
        }
        viewModelScope.launch {
            val current = settings.current()
            val providerId = d.providerId ?: current.defaultProviderId
            val id = conversations.create(providerId, temporary = d.temporary).id
            if (d.providerId != null) conversations.setModel(id, d.providerId, current.providers.firstOrNull { it.id == d.providerId }?.overrideFor(d.model))
            if (d.effort != null) conversations.setEffort(id, d.effort)
            if (d.planMode) conversations.setPlanMode(id, true)
            if (d.disabledTools.isNotEmpty()) conversations.setDisabledTools(id, d.disabledTools)
            runner.send(id, text.trim(), d.attachments)
            onCreated(id)
            // Recent in the model sheet (docs/design/model-picker.md); never in the way of opening the chat.
            runCatching { settings.recordSentModel(conversations.get(id)) }
        }
    }

    /** A new Locus chat with [text] in its box, and [attachments] back on home, for a message that had nowhere to go. */
    private suspend fun keepUnsent(text: String, attachments: List<dev.locus.core.model.Part.Attachment>): String {
        val id = conversations.create(settings.current().defaultProviderId).id
        drafts?.set(id, text)
        draft.value = draft.value.copy(attachments = attachments)
        return id
    }

    fun search(text: String?) {
        query.value = text
    }

    fun setPinned(id: String, pinned: Boolean) {
        viewModelScope.launch { conversations.setPinned(id, pinned) }
    }

    fun rename(id: String, title: String) {
        val clean = title.trim().take(120)
        if (clean.isNotEmpty()) viewModelScope.launch { conversations.rename(id, clean) }
    }

    /**
     * Deletes chat [id]. Its run and helpers stop first, and nothing about it stays in the runner, the browser
     * or the drafts (#338): a running task would otherwise keep spending tokens and acting for a chat that's gone.
     */
    fun delete(id: String) {
        viewModelScope.launch { deleteNow(listOf(id)) }
    }

    /**
     * Deletes the chats selected in All chats (docs/design/chat-selection.md), each as [delete] does one: its run or
     * agent stopped first, then its rows. Only listed chats: an id that isn't one (a helper chat, one already gone)
     * is left alone. The chats go at once rather than one after another, since stopping a run may wait for it.
     * Completes with how many were deleted.
     */
    fun deleteAll(ids: Collection<String>): kotlinx.coroutines.Deferred<Int> = viewModelScope.async { deleteNow(ids) }

    /**
     * Hides [ids] from the lists without deleting anything, for a delete the user can still undo, and starts its
     * window: it is committed when the screen's message goes away, or after a minute if that message was lost, unless
     * undone. [host] is the snackbar host offering its Undo ([unofferedDeletes]). Returns the chats staged: those
     * listed now and not staged already. Their finished and continue notices go now (#669): a tap on one would open a
     * chat that's going.
     */
    fun stageDelete(ids: Collection<String>, host: Any? = null): List<String> = staged.stage(ids, host)

    /**
     * The staged deletes still in their window whose Undo [host] hasn't offered, one list of chats per delete: their
     * message went with an earlier host (Back finished the activity, a rotation). The screen offers Undo for each again;
     * each window starts again with that message.
     */
    suspend fun unofferedDeletes(host: Any): List<List<String>> = staged.unoffered(host)

    /** Brings the staged chats [ids] back, untouched, and stops their window. Returns those brought back; a chat whose commit has begun can't come back. */
    fun undoDelete(ids: Collection<String>): Set<String> = staged.undo(ids)

    /**
     * Commits the staged chats [ids] now, before their window ends (the screen's message went), as [deleteAll] does,
     * except a chat that started working meanwhile, or that is on screen or has a draft typed since it was staged,
     * which is kept ([deleteOutcomes]). A chat no longer staged (undone, or opened) is left alone. Once per chat: a
     * second call joins the first. Completes with how many of [ids] were deleted.
     */
    fun commitDelete(ids: Collection<String>): kotlinx.coroutines.Deferred<Int> = staged.commit(ids)

    /**
     * Deletes [ids] (listed chats only) and returns how many went. One that fails (a database error) doesn't stop
     * the others or bring the app down: it stays listed, and the count says so.
     */
    internal suspend fun deleteNow(ids: Collection<String>): Int = staged.deleteNow(ids)

    /** Pins (or unpins) every chat in [ids]: All chats' selection. */
    fun setPinned(ids: Collection<String>, pinned: Boolean) {
        viewModelScope.launch { ids.forEach { conversations.setPinned(it, pinned) } }
    }

    /**
     * Of [ids], the chats an export may still hand on now: checked again once the files are made, so a lock that came
     * on meanwhile (Locus locked itself) keeps a locked chat's file from being shared or saved.
     */
    fun exportable(ids: Collection<String>): Set<String> {
        val lock = appLock?.status?.value ?: dev.locus.core.model.AppLockStatus()
        return ids.filterNotTo(HashSet()) { lock.redactInApp(it) }
    }

    /** Whether a selection's export can be saved into the workspace. */
    val canSaveExports: Boolean get() = files != null

    /** Copies chat [id]'s export into the workspace's `exports` folder (never overwriting); returns its workspace path. */
    suspend fun saveExport(id: String, name: String, source: java.io.File): String =
        saveChatExport(checkNotNull(files) { "no workspace" }, name, source, conversations.originOf(id))

    /**
     * The chats [ids] as an export takes them (docs/design/chat-selection.md): a Locus chat's shown branch, an agent
     * chat's transcript with its agent as the replier. A locked chat this session hasn't unlocked is never included,
     * whatever the screen asked for; nor is a chat that's gone. An agent chat's items shortened for storage get their
     * full text back from their files, or [notKept] after them where a file is gone (#677), as the chat's own Share.
     */
    internal suspend fun exportChats(ids: Collection<String>, notKept: String): List<ChatToExport> {
        val allowed = exportable(ids)
        val agents = conversations.agentOfChat.first()
        val custom = settings.current().customAgents
        return ids.distinct().filter { it in allowed }.mapNotNull { id ->
            val chat = conversations.get(id) ?: return@mapNotNull null
            if (chat.external) {
                val ext = external ?: return@mapNotNull null
                val transcript = ext.transcript(id) ?: return@mapNotNull null
                val replier = agents[id]?.let { rowAgent(it, custom).name }
                val items = dev.locus.feature.chat.agents.fullExportItems(transcript.items, notKept) { item -> item.shortened?.let { ext.fullText(id, it) } }
                ChatToExport(chat.title, chat.createdAt, items, replier, id = id)
            } else {
                val history = conversations.history(id)
                // A long chat's transcript is built off the main thread.
                ChatToExport(chat.title, chat.createdAt, kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { transcriptItems(history) }, id = id)
            }
        }
    }
}

/** A model id whose family logo stands for [source] on an imported chat's badge. */
internal fun importedLogoHint(source: dev.locus.core.model.ChatImportSource): String = when (source) {
    dev.locus.core.model.ChatImportSource.CHATGPT -> "gpt"
    dev.locus.core.model.ChatImportSource.CLAUDE -> "claude"
}
