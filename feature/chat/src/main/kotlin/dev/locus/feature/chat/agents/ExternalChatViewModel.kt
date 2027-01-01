package dev.locus.feature.chat.agents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.agent.originOf
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentQuotaState
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.repository.ChangeRepository
import dev.locus.core.data.repository.TrackedChange
import dev.locus.feature.chat.ChangeActions
import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.AcpSessionPage
import dev.locus.core.data.acp.ExternalAttachment
import dev.locus.core.data.acp.ExternalFile
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.data.acp.LocalFileRefs
import dev.locus.core.data.acp.ProjectFiles
import dev.locus.core.data.repository.WorkspaceRepository
import dev.locus.core.model.Part
import dev.locus.feature.chat.importEach
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the chat's header and empty state say about the agent: its name, logo and where it runs ([projectId]'s folder). */
data class ExternalChatHeader(
    val title: String,
    val spec: ExternalAgentSpec,
    val where: ExternalWhere,
    val projectId: String? = null,
    /** A Locus chat turned into this agent's (docs/design/unified-agent-chats.md): it can go back while nothing was sent. */
    val adopted: Boolean = false,
    /** The project's name, for the chip under the title; null outside a project. */
    val projectName: String? = null,
    /** When the chat started, for its export. */
    val createdAt: Long = 0,
    /** Whether Locus may run commands of its own on the machine: an install, a sign-in (ssh_exec isn't set to Deny). */
    val machineCommands: Boolean = true,
    /** In a project, on a machine or in a folder that isn't the one the project is linked to: the header says where. */
    val awayFromLink: Boolean = false,
    /** Auto is on: the reviewer answers the agent's permission questions (docs/design/auto-mode.md, "Coding agents"). */
    val auto: Boolean = false,
) {
    /** On a machine that was removed from Settings: it can be read, not go on. */
    val machineGone: Boolean get() = (where as? ExternalWhere.Ssh)?.hostLabel?.isEmpty() == true

    /** Signing in runs the agent's own login on the machine, shown in the sign-in sheet; else the command is shown to run there. */
    val signsInOnMachine: Boolean get() = machine != null && spec.login != null && machineCommands

    /** The machine's name; null on the phone. */
    val machine: String? get() = (where as? ExternalWhere.Ssh)?.hostLabel
}

/** An external-agent chat (docs/design/external-agents.md, "The chat"). The agent itself lives in [ExternalAgents]. */
// One small function per action in the chat (send, stop, permissions, sign-in); each forwards to the session or
// [ExternalAgents], so grouping them elsewhere would add a layer without removing any.
@Suppress("TooManyFunctions")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@HiltViewModel(assistedFactory = ExternalChatViewModel.Factory::class)
class ExternalChatViewModel @AssistedInject constructor(
    @Assisted private val chatId: String,
    private val external: ExternalAgents,
    private val changes: ChangeRepository,
    private val workspace: WorkspaceRepository,
    private val conversations: dev.locus.core.data.repository.ConversationRepository,
    /** The box's unsent text, kept like a Locus chat's (#319), and handed over when a Locus chat became this one. */
    private val drafts: dev.locus.core.data.repository.ChatDrafts,
    /** Where Share's "Save to workspace" writes the export. */
    private val exportFiles: dev.locus.core.agent.tools.Workspace,
    private val projects: dev.locus.core.data.repository.ProjectRepository,
    /** Sends attached files the way the agent takes them (docs/design/unified-agent-chats.md, "Attachments"). */
    private val attachFiles: dev.locus.core.data.acp.AgentAttachments,
    /**
     * Deletes the chat with what hangs off it (the draft, the lock entry and the share copies, #702), as the chat
     * list does, on the application scope.
     */
    private val deletes: dev.locus.feature.chat.StagedChatDeletes,
    /** The quotes waiting in the box (docs/design/quote-reply.md), part of the draft; null keeps them in memory (tests). */
    quoteDrafts: dev.locus.core.data.repository.QuoteDrafts? = null,
    /** Which chats are locked: their sessions are listed without a title. Null in tests without it. */
    private val appLock: dev.locus.core.data.lock.AppLock? = null,
) : ViewModel() {
    private val session = MutableStateFlow<ExternalAgentSession?>(null)

    /** What the agent is told when it next starts, for its sheet. */
    internal val brief = ChatBrief(chatId, external, conversations, session, viewModelScope)

    /** False until the chat is looked up; then [header] null means it's gone (deleted elsewhere). */
    private val _found = MutableStateFlow<Boolean?>(null)
    val found: StateFlow<Boolean?> = _found.asStateFlow()

    val state: StateFlow<ExternalChatState> = session.flatMapLatest { it?.state ?: emptyFlow() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ExternalChatState())

    /** [state] split for the screen ([ExternalScreenFlows]): a streamed chunk redraws only the part that shows it. */
    private val flows = ExternalScreenFlows(state, viewModelScope)

    /** [state] as the screen draws it ([forScreen]): the same from one streamed chunk to the next. */
    val screen: StateFlow<ExternalChatState> = flows.screen

    /** The reply being written, apart from [screen]: only the live reply reads it. */
    val streamed: StateFlow<String> = flows.streamed

    /** The thought being written and running tool calls' output, apart from [screen]: only their rows read them. */
    internal val liveSteps: StateFlow<ExternalLiveSteps> = flows.liveSteps

    /** The agent's terminals' live output, apart from [screen]: only the terminal blocks read it. */
    val terminals: StateFlow<Map<String, dev.locus.core.data.acp.ExternalTerminalView>> = flows.terminals

    /** The chat's title as soon as the chat is looked up, before the agent's session is open. */
    val title: StateFlow<String> = conversations.observe(chatId).map { it?.title.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    val header: StateFlow<ExternalChatHeader?> = session.flatMapLatest { s ->
        if (s == null) {
            emptyFlow()
        } else {
            val rules = external.chats.map { rows -> rows.firstOrNull { it.id == chatId }?.projectId }.distinctUntilChanged().flatMapLatest(external.machines::rules)
            combine(external.chats, conversations.observe(chatId), projects.all, rules, external.auto.on) { rows, chat, all, machine, auto ->
                val on = s.where as? ExternalWhere.Ssh
                val row = rows.firstOrNull { it.id == chatId }
                // Made from a Locus chat: it still has the prompt that chat was made with (an agent's own has none).
                ExternalChatHeader(
                    row?.title ?: s.spec.name, s.spec, s.where, row?.projectId,
                    adopted = chat?.systemPrompt?.isNotBlank() == true,
                    projectName = all.firstOrNull { it.id == row?.projectId }?.name,
                    createdAt = chat?.createdAt ?: 0,
                    machineCommands = machine.commands,
                    awayFromLink = on != null && (machine.link?.hostId != on.hostId || machine.link?.folder != on.cwd),
                    auto = auto,
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The files the agent wrote through Locus, by turn (a user message's key); queried only while the screen collects it. */
    val changed: StateFlow<Map<String, List<TrackedChange>>> = changes.observe(chatId).map { list -> list.groupBy { it.turnId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Each finished turn's receipt (docs/design/external-agents.md, "After a turn"), by the user's message it answered: the latest run of it. */
    val receipts: StateFlow<Map<String, dev.locus.core.data.acp.AgentTurnRecord>> = external.turnLog.observe(chatId)
        .map { list -> list.filter { it.turnKey != null }.associateBy { it.turnKey!! } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** The install running where this chat's agent runs: in Locus's Linux, or on its machine. */
    val install: StateFlow<AgentInstall?> = session.flatMapLatest { s ->
        val host = (s?.where as? ExternalWhere.Ssh)?.hostId ?: return@flatMapLatest external.install
        external.machines.install.map { i -> i?.takeIf { it.hostId == host } }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The sign-in running where this chat's agent runs, when it's this agent's. */
    val signIn: StateFlow<AgentSignIn?> = combine(external.signIns.current, session) { current, s ->
        current?.takeIf { s != null && it.agentId == s.spec.id && it.hostId == (s.where as? ExternalWhere.Ssh)?.hostId }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** This chat's agent's plan quota as known (docs/design/external-agents.md, "Plan quota"). */
    val quota: StateFlow<AgentQuotaState?> = combine(external.quotas.states, session) { states, s -> s?.let { states[it.spec.id] } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Credits this chat's turns used, when the agent says (Kiro). */
    val chatCredits: StateFlow<Double?> = external.quotas.chatCredits.map { it[chatId] }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The plan sheet's Refresh: read now, whatever the interval. */
    fun refreshQuota() {
        session.value?.takeIf { it.where is ExternalWhere.Phone }?.let { external.refreshQuota(it.spec.id, force = true) }
    }

    init {
        viewModelScope.launch {
            // The saved transcript at once; the agent starts in the background (no Reconnect needed).
            val s = external.show(chatId)
            _found.value = s != null
            session.value = s
            // The chat showing is a time to read its agent's plan, as often as its policy allows; on the phone only.
            if (s != null && s.where is ExternalWhere.Phone) external.refreshQuota(s.spec.id)
        }
    }

    /** Files that couldn't be attached or sent, and why; the dock says so until it's closed. */
    private val _attachNotice = MutableStateFlow<AttachNotice?>(null)
    val attachNotice: StateFlow<AttachNotice?> = _attachNotice.asStateFlow()

    fun dismissAttachNotice() {
        _attachNotice.value = null
    }

    /** Files waiting to go with the next message (Locus's copies in the workspace's inbox). */
    private val _attachments = MutableStateFlow<List<Part.Attachment>>(emptyList())
    val attachments: StateFlow<List<Part.Attachment>> = _attachments.asStateFlow()

    /**
     * Sends [text] with what goes with it: the project files it names (`@` mentions, as links or their text,
     * docs/design/external-agents.md, "Files and pictures") on the phone, and the pictures waiting.
     */
    @Volatile private var deleted = false

    /** The box's draft, kept and written as every chat's is ([dev.locus.feature.chat.DraftKeeper]). */
    private val draft = dev.locus.feature.chat.DraftKeeper(viewModelScope, drafts, chatId)

    /** The text left in the box: what was typed here before, or what the Locus chat this was had in its box. */
    val savedDraft: String? get() = draft.saved

    /** The box's text changed: kept in memory now, written once typing pauses, so it survives the app being closed. */
    fun setDraft(text: String) = draft.set(text)

    private val _returned = MutableStateFlow<String?>(null)

    /** Words given back to the box while the chat is open (a reply from its notification that wasn't sent), until [returnedDone]. */
    val returned: StateFlow<String?> = _returned.asStateFlow()

    fun returnedDone(text: String) {
        _returned.compareAndSet(text, null)
    }

    init {
        // Given back before this screen opened: the saved draft has them already.
        drafts.take(chatId)
        viewModelScope.launch {
            drafts.arrivals(chatId).filterNotNull().collect {
                val text = drafts.take(chatId)?.text?.takeIf { it.isNotBlank() } ?: return@collect
                // What the keeper had is older than the draft now saved; the box writes the new one.
                draft.forget()
                _returned.update { before -> dev.locus.core.data.repository.joinedDraft(before, text) }
            }
        }
    }

    /** Sends the message that didn't reach the agent again ([ExternalChatState.unsent]). */
    fun resend() = session.value?.resend()

    /** Drops the message that didn't reach the agent; returns its text, for the box. */
    fun discardUnsent(): String? = session.value?.discardUnsent()

    /** Writes an export of this chat to the workspace (Share's "Save to workspace"); returns its workspace path. */
    suspend fun saveExport(name: String, source: java.io.File): String = dev.locus.feature.chat.saveChatExport(exportFiles, name, source, conversations.originOf(chatId))

    /**
     * Runs [work] in order with [s]'s sends: each one's files go before its prompt, and a second Send never overtakes
     * or vanishes. It ends whether or not the chat is still on screen ([dev.locus.core.data.acp.SendGate]).
     */
    private fun inOrder(s: ExternalAgentSession, files: Boolean = false, work: suspend () -> Unit) = s.sends.offer(files) { withContext(Dispatchers.Main.immediate) { work() } }

    /**
     * Sends [text] and the files waiting; while the agent works it waits in the queue for the turn to end. The files
     * are copied or uploaded now, in order with the sends before; one that can't go is left out and named. False only when the chat has no session yet (the
     * text stays in the box).
     */
    fun send(text: String): Boolean {
        val s = session.value ?: return false
        val files = _attachments.value
        val quotes = quoting.current()
        // Plain Markdown with the quotes; only the user's own words (comments and the box) are searched for `@` files.
        val message = dev.locus.core.agent.QuoteWords.markdown(quotes, text)
        val words = dev.locus.core.agent.QuoteWords.userWords(quotes, text)
        inOrder(s, files = files.isNotEmpty()) {
            val where = s.where
            // The agent's capabilities as they are when this send's turn comes (it may have started meanwhile).
            val agent = s.state.value.agent
            val mentioned = orElse(emptyList()) {
                if (where is ExternalWhere.Phone) external.mentionBlocks(where, mentionedPaths(words), embed = agent?.promptEmbedded == true) else emptyList()
            }
            val pending = files.map { dev.locus.core.data.acp.AgentAttachments.Pending(it.name, it.path, it.mimeType, it.sizeBytes) }
            val refused = pending.map { dev.locus.core.data.acp.AttachResult.Failed(it.name, dev.locus.core.data.acp.AttachRefusal.NO_ROUTE) }
            val results = if (pending.isEmpty()) emptyList() else s.sends.files(giveBack = { giveBack(s, text, quotes, files) }) { onFile ->
                orElse(refused) { attachFiles.blocks(where, dev.locus.core.data.acp.AttachCaps.of(agent), pending, onFile = onFile) }
            }
            val attached = results.filterIsInstance<dev.locus.core.data.acp.AttachResult.Sent>().map { it.block to it.shown }
            s.sends.leftOut.update { it + results.filterIsInstance<dev.locus.core.data.acp.AttachResult.Failed>() }
            val sent = mentioned + attached
            if (message.isBlank() && sent.isEmpty()) return@inOrder
            s.send(message, sent.map { it.first }, sent.map { it.second })
            attachFiles.sent(pending, results)
        }
        draft.replace("")
        _attachments.value = emptyList()
        quoting.sent(quotes)
        return true
    }

    /**
     * The file going to the agent now, by name, for the line above the box; null while none is. A file that is there at
     * once (most, on the phone) isn't named: the line would only flash.
     */
    val sendingFile: StateFlow<String?> = session.flatMapLatest { it?.sends?.file ?: flowOf(null) }
        .transformLatest { name ->
            if (name != null) kotlinx.coroutines.delay(SHOW_FILE_AFTER_MS)
            emit(name)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Stops the files going to the agent: their message goes back into the box, with the files. */
    fun stopSending() = session.value?.sends?.stopFiles()

    /**
     * A message stopped before it went: its [text] after what's typed since, its [quotes] and [files] to the ones waiting. The
     * quotes come back as quotes, so the next send doesn't take their words for the user's.
     */
    private fun giveBack(s: ExternalAgentSession, text: String, quotes: List<dev.locus.core.model.QuotedPassage>, files: List<Part.Attachment>) {
        drafts.add(chatId, text)
        // All of them, also past the most one can add: none is lost for what was quoted since.
        quoting.putBack(quotes, most = Int.MAX_VALUE)
        s.sends.returned.update { it + files }
    }

    /** The box's quotes: the agent's replies may have read anything, so each counts as outside content if it moves. */
    private val quoting = dev.locus.feature.chat.PendingQuotes(chatId, quoteDrafts ?: dev.locus.core.data.repository.QuoteDrafts(null), viewModelScope) {
        dev.locus.core.model.QuoteOrigin.OUTSIDE
    }.also { it.onDisk(true) }

    init {
        // Files a send left out, also one that ended after this chat's screen was closed before.
        viewModelScope.launch {
            session.flatMapLatest { it?.sends?.leftOut ?: emptyFlow() }.collect { failed ->
                if (failed.isEmpty()) return@collect
                noticeOf(failed.map { it.name to it.why })
                session.value?.sends?.leftOut?.update { it - failed.toSet() }
            }
        }
        // Files of a send that was stopped, also by an earlier screen of this chat.
        viewModelScope.launch {
            session.flatMapLatest { it?.sends?.returned ?: emptyFlow() }.collect { back ->
                if (back.isEmpty()) return@collect
                _attachments.update { back + it }
                session.value?.sends?.returned?.update { it - back.toSet() }
            }
        }
        // Home's message with files for a machine: sent as from this chat's box, so what can't go is said here.
        viewModelScope.launch {
            session.first { it != null }
            external.takeFirst(chatId)?.let { first ->
                _attachments.value = first.files
                send(first.text)
            }
        }
    }

    /** The passages quoted for the next message, oldest first. */
    val quotes: StateFlow<List<dev.locus.core.model.QuotedPassage>> = quoting.quotes

    /** Quote, Quote reply, Remove and a comment, for the screen. */
    internal fun quoteActions() = dev.locus.feature.chat.QuoteActions(add = quoting::add, addWhole = quoting::add, remove = quoting::remove, setComment = quoting::setComment)

    /**
     * Sends [text] said in voice mode (docs/design/voice-mode.md, "Coding-agent chats"): the same send, so it queues while
     * the agent works, but the box's draft and the files waiting there stay for the box.
     */
    fun sendSpoken(text: String) {
        val s = session.value ?: return
        if (text.isBlank()) return
        inOrder(s) { s.send(text) }
    }

    /** Changes queued message [id] to [text]; one that went meanwhile goes as a new message, after the sends before. */
    fun editQueued(id: String, text: String) {
        val s = session.value ?: return
        draft.replace("")
        inOrder(s) { s.editQueued(id, text) }
    }

    /** Takes queued message [id] back. */
    fun removeQueued(id: String) = session.value?.removeQueued(id)

    /** Queued message [id] now: steered into the turn where the agent takes that, else Stop & send. */
    fun sendNow(id: String) = session.value?.sendNow(id)

    /** Drops the queued messages that weren't sent (the banner's Discard). */
    fun discardQueue() = session.value?.discardQueue()

    /**
     * Copies picked, shot or pasted files in, as a Locus chat does, but within what an agent may get: a credential's
     * name or a file the phone hasn't room to send is kept out before it's copied, and one holding a vault value is removed once read
     * (the inbox is the agent's to read); the dock says which and why. A file picked from the session's own folder isn't copied. Completes with how many couldn't be read.
     */
    fun attach(uris: List<android.net.Uri>): Deferred<Int> = viewModelScope.async {
        val where = session.value?.where
        val waiting = _attachments.value.toMutableList()
        val limit = dev.locus.core.data.repository.ImportLimit(
            inPlace = { attachFiles.inPlace(where, it) },
            needs = { size -> attachFiles.needs(where, waiting.filterNot { attachFiles.inPlace(where, java.io.File(it.path)) }.map { it.sizeBytes }, size) },
            refuseName = dev.locus.core.remote.SyncRules::isSecretName,
        )
        val refused = mutableListOf<Pair<String, dev.locus.core.data.acp.AttachRefusal>>()
        val (added, failed) = importEach(uris, { a -> a?.let { workspace.discardImported(it) } }) { uri ->
            try {
                workspace.importAttachment(uri, limit = limit).also { waiting += it }
            } catch (e: dev.locus.core.data.repository.AttachmentRefusedException) {
                refused += e.name to e.why
                null
            }
        }
        val files = added.filterNotNull()
        val kept = try {
            files.filter { a ->
                val why = attachFiles.check(java.io.File(a.path), a.name) ?: return@filter true
                workspace.discardImported(a)
                refused += a.name to why
                false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            files.forEach { workspace.discardImported(it) }
            throw e
        }
        _attachments.update { it + kept }
        noticeOf(refused)
        failed
    }

    private fun noticeOf(failed: List<Pair<String, dev.locus.core.data.acp.AttachRefusal>>) {
        if (failed.isNotEmpty()) _attachNotice.value = AttachNotice(failed)
    }

    fun removeAttachment(a: Part.Attachment) = _attachments.update { it - a }

    /** Sets one of the agent's options ([dev.locus.core.data.acp.AcpConfigOption]); a switch takes "true" or "false". */
    fun setOption(id: String, value: String) = session.value?.setOption(id, value)

    /** Stops the agent's command in terminal [id]. */
    fun killTerminal(id: String) = session.value?.killTerminal(id)

    /**
     * The files the agent sent or named, as the chat shows them ([ExternalFileView]), by [fileKey]: looked up
     * again when a new one appears and when a turn ends (a file it named may have been written since).
     */
    val files: StateFlow<Map<String, ExternalFileView>> = session.flatMapLatest { s ->
        if (s == null) {
            emptyFlow()
        } else {
            // From the state without the text being written, so a reply's files are looked up when it's done, not per chunk.
            s.state.map { it.forScreen() }.distinctUntilChanged().map { st -> fileRefs(st) to st.working }.distinctUntilChanged().flowOn(Dispatchers.Default).mapLatest { (refs, _) ->
                val onPhone = s.where is ExternalWhere.Phone
                refs.mapValues { (_, ref) ->
                    when (ref) {
                        is ExternalFile -> external.fileView(chatId, ref, onPhone)
                        else -> external.fileView(chatId, (ref as LocalFileRefs.Ref).path, ref.path.substringAfterLast('/'), onPhone)
                    }
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /**
     * The full text of the items shortened for storage ([ExternalItem.shortened]), by item key, for those whose file
     * is still on the phone: looked up again when the shortened items change, which is only when the chat opens.
     */
    val fullTexts: StateFlow<Map<String, java.io.File>> = session.flatMapLatest { s ->
        if (s == null) {
            emptyFlow()
        } else {
            s.state.map { it.forScreen() }.distinctUntilChanged().map { st -> st.transcript.items.mapNotNull { i -> i.shortened?.let { i.key to it } } }.distinctUntilChanged().flowOn(Dispatchers.Default).mapLatest { list ->
                list.mapNotNull { (key, shortened) -> external.fullText(chatId, shortened)?.let { key to it } }.toMap()
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** The full text of [item] shortened for storage, when its file is still on the phone: Share puts it back (#677). */
    suspend fun fullTextOf(item: ExternalItem): java.io.File? = item.shortened?.let { external.fullText(chatId, it) }

    /** The workspace path of a file the agent names on the phone (`/workspace/…`), for Locus's viewer; null for anything else. */
    fun workspacePathOf(path: String): String? {
        val onPhone = session.value?.where is ExternalWhere.Phone
        val rel = path.removePrefix(ProjectFiles.GUEST_ROOT + "/").takeIf { onPhone && path.startsWith(ProjectFiles.GUEST_ROOT + "/") }
        return rel?.takeIf { r -> r.split('/').none { it == ".." || it.isEmpty() } }
    }

    /** The agent's earlier sessions sheet; null while closed. */
    private val _sessions = MutableStateFlow<SessionsUi?>(null)
    internal val sessions: StateFlow<SessionsUi?> = _sessions.asStateFlow()

    /** The sheet with the last list at once when there is one, while the agent is asked again. */
    fun showSessions() {
        _sessions.value = SessionsUi.Loading
        viewModelScope.launch {
            val s = session.value
            val cached = s?.let(external::cachedSessions)?.let { withoutLockedTitles(it, s) }
            _sessions.update { now -> if (now == SessionsUi.Loading) SessionsUi.opening(cached, s?.sessionIdNow) else now }
            loadSessions(null)
        }
    }

    private suspend fun withoutLockedTitles(page: AcpSessionPage, s: ExternalAgentSession): AcpSessionPage =
        external.withoutLockedTitles(page, s.spec.id, (s.where as? ExternalWhere.Ssh)?.hostId, appLock)

    fun moreSessions() {
        val loaded = _sessions.value as? SessionsUi.Loaded ?: return
        if (loaded.next == null || loaded.loadingMore) return
        _sessions.value = loaded.copy(loadingMore = true)
        loadSessions(loaded.next)
    }

    fun hideSessions() {
        _sessions.value = null
    }

    private fun loadSessions(cursor: String?) {
        val s = session.value ?: return
        viewModelScope.launch {
            // An agent that can't list says why, with Retry; leaving the chat cancels the ask.
            val asked = runCatching { withoutLockedTitles(external.sessionsOf(s, cursor), s) }
            asked.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
            // The chat's own session is open already: it isn't listed.
            _sessions.update { now -> SessionsUi.answered(now, cursor, asked, own = s.sessionIdNow) }
        }
    }

    /**
     * Deletes earlier session [info] from the agent's list (session/delete), once the user confirmed. The sheet shows it
     * working, then drops the row, or keeps it with the agent's refusal.
     */
    fun deleteSession(info: AcpSessionInfo) {
        val s = session.value
        val loaded = (_sessions.value as? SessionsUi.Loaded)?.takeIf { it.deletion?.busy != true }
        if (s == null || loaded == null) return
        _sessions.value = loaded.copy(deletion = SessionsUi.Deletion(info.sessionId, busy = true))
        viewModelScope.launch {
            val done = runCatching { external.deleteSessionOf(s, info.sessionId) }
            done.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
            _sessions.update { now -> (now as? SessionsUi.Loaded)?.deleted(info.sessionId, done.exceptionOrNull()) ?: now }
        }
    }

    /** An earlier session or a switch that [ExternalAgents] refused to open, for a message once; [refusedShown] clears it. */
    private val _refused = MutableStateFlow(false)
    val refused: StateFlow<Boolean> = _refused.asStateFlow()

    fun refusedShown() {
        _refused.value = false
    }

    /**
     * Opens earlier session [info] as its own chat; [onOpen] gets the chat's id. An agent removed meanwhile opens nothing
     * and [refused] says so.
     */
    fun openSession(info: AcpSessionInfo, onOpen: (String) -> Unit) {
        viewModelScope.launch {
            // The sheet closes too: it would cover the message.
            val refuse = { _sessions.value = null; _refused.value = true }
            val id = createdOrNull(refuse) { external.openSession(chatId, info.sessionId, info.title) } ?: return@launch
            _sessions.value = null
            onOpen(id)
        }
    }

    fun stop() = session.value?.stop()

    fun answer(id: Long, optionId: String?) = session.value?.answer(id, optionId)

    /** The user's answer to the agent's question [id] (elicitation): accept with the form's values, decline or cancel. */
    fun answerQuestion(id: Long, answer: dev.locus.core.data.acp.AcpElicitAnswer) {
        session.value?.answerQuestion(id, answer)
    }

    /** What's filled into the agent's open questions; it goes with the question. */
    internal val forms = QuestionForms()

    init {
        viewModelScope.launch { state.map { s -> s.questions.map { it.id }.toSet() }.distinctUntilChanged().collect(forms::keep) }
    }

    /** An opened link's Done: the card goes; the agent goes on when the page it sent is finished. */
    fun dismissQuestion(id: Long) {
        session.value?.dismissQuestion(id)
    }

    /** Auto on or off, for every chat. */
    fun setAuto(on: Boolean) = viewModelScope.launch { external.auto.set(on) }

    fun setMode(modeId: String) = session.value?.setMode(modeId)

    fun authenticate(methodId: String) = session.value?.authenticate(methodId)

    fun reconnect() = session.value?.reconnect()

    fun retry() = session.value?.retry()

    fun dismissFailure() = session.value?.dismissFailure()

    /** Sends the message of the turn the connection dropped in again, as a new message ([ExternalChatState.cutOff]). */
    fun sendAgain() = session.value?.sendAgain()

    /** Closes the banner of the turn the connection dropped in. */
    fun dismissCutOff() = session.value?.dismissCutOff()

    /** Starts the agent without Locus's sign-in check, for when the user knows it's signed in another way. */
    fun tryAnyway() = session.value?.reconnect(anyway = true)

    fun startSignIn() {
        val s = session.value ?: return
        viewModelScope.launch { external.signIn(s.spec.id, (s.where as? ExternalWhere.Ssh)?.hostId, conversations.get(chatId)?.projectId) }
    }

    fun submitSignIn(code: String) = external.signIns.submit(code)

    fun answerSignIn(yes: Boolean) = external.signIns.answer(yes)

    fun cancelSignIn() = external.signIns.cancel()

    fun dismissSignIn() = external.signIns.dismiss()

    /** Signed in: the agent starts again and the message that was waiting goes by itself. */
    fun signedIn() {
        external.signIns.dismiss()
        session.value?.reconnect()
    }

    fun install() {
        val s = session.value ?: return
        val host = (s.where as? ExternalWhere.Ssh)?.hostId ?: return external.install(s.spec.id)
        viewModelScope.launch { external.machines.install(s.spec.id, host, conversations.get(chatId)?.projectId) }
    }

    private val onMachine: Boolean get() = session.value?.where is ExternalWhere.Ssh

    fun cancelInstall() = if (onMachine) external.machines.cancelInstall() else external.cancelInstall()

    fun dismissInstall() = if (onMachine) external.machines.dismissInstall() else external.dismissInstall()

    /**
     * Deletes this chat, as the chat list does ([dev.locus.feature.chat.StagedChatDeletes.deleteDetached]): on the
     * application scope, so leaving the screen meanwhile doesn't skip what goes with it. Then [onDone]; if it couldn't
     * be deleted, the chat stays and [deleteFailed] says so.
     */
    fun delete(onDone: () -> Unit) {
        deleted = true
        viewModelScope.launch {
            if (deletes.deleteDetached(listOf(chatId)).await() > 0) {
                onDone()
            } else {
                deleted = false
                _deleteFailed.trySend(Unit)
            }
        }
    }

    /** Kept until the screen reads it, so a failure while it was away (a rotation) is still said. */
    private val _deleteFailed = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** A [delete] that failed: the chat is still there, and the screen says so as the chat list does. */
    val deleteFailed: kotlinx.coroutines.flow.Flow<Unit> = _deleteFailed.receiveAsFlow()

    private val _switchFailed = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** A [switchTo] that made no chat; kept until the screen reads it, like [deleteFailed]. */
    val switchFailed: kotlinx.coroutines.flow.Flow<Unit> = _switchFailed.receiveAsFlow()

    /** The changes card's checks and Undo, for the agent's writes. */
    val changeActions = ChangeActions(
        check = { changes.check(it) },
        checkTurn = { changes.checkTurn(chatId, it) },
        undo = { ids -> undo(ids = ids) },
        undoTurn = { turn -> undo(turnId = turn) },
    )

    private fun undo(ids: List<Long> = emptyList(), turnId: String? = null) {
        viewModelScope.launch { changeUndo.run(ids, turnId) }
    }

    private val changeUndo = dev.locus.feature.chat.ChangeUndo(changes, chatId) { changes.undoNotes.add(chatId, it) }

    /** Undos that couldn't put everything back, for the screen to say. */
    val undoProblems: kotlinx.coroutines.flow.Flow<dev.locus.core.data.repository.UndoOutcome> = changeUndo.problems

    /**
     * Gives this chat back to Locus (it was a Locus chat, and nothing was sent to the agent): the agent stops, and the
     * chat route shows Locus's chat again with the box's text.
     */
    fun unadopt() {
        viewModelScope.launch {
            draft.flush()
            drafts.get(chatId)?.let { drafts.set(chatId, it) }
            external.unadopt(chatId)
        }
    }

    /** The other agents, with their state on the phone, for `/acp` and their words here ("Switch to"). */
    internal val others: StateFlow<List<AgentRow>> = combine(external.agents, external.statuses, session) { specs, statuses, s ->
        specs.filter { it.id != s?.spec?.id }.map { AgentRow(it, statuses[it.id] ?: dev.locus.core.data.acp.AgentPhoneStatus.CHECKING) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * A new chat with [agentId] in this chat's project, where this one runs (the same computer, or the phone), with
     * [draft] in its box; [onOpen] opens it. This chat stays as it is. An agent or a computer removed
     * meanwhile, or any other failure, opens nothing, keeps the draft here and [refused] or [switchFailed] says so.
     */
    fun switchTo(agentId: String, draft: String, onOpen: (String, String?) -> Unit) {
        val s = session.value ?: return
        viewModelScope.launch {
            val on = s.where as? ExternalWhere.Ssh
            var refused = false
            val id = orElse(null) {
                createdOrNull({ refused = true }) { external.create(agentId, conversations.get(chatId)?.projectId, on?.hostId, folder = on?.cwd) }
            }
            if (id == null) {
                if (refused) _refused.value = true else _switchFailed.trySend(Unit)
                return@launch
            }
            this@ExternalChatViewModel.draft.replace("")
            // The quotes go with the draft.
            quoting.moveTo(id)
            onOpen(id, draft.takeIf { it.isNotBlank() })
        }
    }

    override fun onCleared() {
        // What's left in the box is kept for next time: the last keystrokes, whatever the pause was waiting for.
        if (!deleted) draft.flush()
        // The agent stops once it's idle: leaving the chat doesn't cut a running turn short.
        external.left(chatId)
    }

    @AssistedFactory
    interface Factory {
        fun create(chatId: String): ExternalChatViewModel
    }
}

/** How long a file may take to go before it's named above the box. */
private const val SHOW_FILE_AFTER_MS = 400L

/** What [work] gives, or [other] when it fails: a file that can't be read never holds back the message it's with. */
private suspend fun <T> orElse(other: T, work: suspend () -> T): T = try {
    work()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (_: Exception) {
    other
}

/** Every file in [state]'s transcript the chat shows a card for, by [fileKey]: the ones the agent sent, and the local files its replies name. */
internal fun fileRefs(state: ExternalChatState): Map<String, Any> {
    val out = LinkedHashMap<String, Any>()
    state.transcript.items.forEach { item ->
        when (item) {
            is ExternalItem.Agent -> {
                item.files.forEach { out[fileKey(it)] = it }
                if ('[' in item.text) LocalFileRefs.extract(item.text).refs.forEach { out[fileKey(it)] = it }
            }
            is ExternalItem.Tool -> item.call.content.forEach { c -> if (c is dev.locus.core.data.acp.AcpToolContent.File) out[fileKey(c.file)] = c.file }
            else -> Unit
        }
    }
    return out
}

