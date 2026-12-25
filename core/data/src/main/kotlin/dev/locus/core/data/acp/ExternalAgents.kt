package dev.locus.core.data.acp

import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.agent.ExternalRuns
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.ChangeRepository
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.ssh.SshService
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.ExternalAgentChatDao
import dev.locus.core.database.ExternalAgentChatEntity
import dev.locus.core.database.ExternalAgentChatRow
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxNotInstalledException
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.linux.PipedLife
import dev.locus.core.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** How an agent stands in Locus's Linux, for the Agents screen. */
enum class AgentPhoneStatus {
    /** Checking with `command -v`. */
    CHECKING,

    /** Locus's Linux isn't set up, so nothing runs on the phone yet. */
    LINUX_MISSING,

    /**
     * No build for the phone's Linux: only on a desktop over SSH. Also one with none for this processor ([ExternalAgentSpec.phoneWithdrawn])
     * with no copy in Locus's Linux, or no Linux: it can't be installed there.
     */
    DESKTOP_ONLY,
    NOT_INSTALLED,
    INSTALLED,

    /** Installed; whether it's signed in is being checked, with no earlier answer. A chat can start. */
    CHECKING_SIGN_IN,

    /** Its sign-in file isn't there, or its last start asked the user to sign in. */
    NEEDS_SIGN_IN,

    /** Signed in (its sign-in file is there), or its last start opened a session. */
    READY,

    /**
     * Installed and not signed in, and it needs no sign-in ([ExternalAgentSpec.signInOptional]): it works on its own
     * free models. Ready to start; not signed in (no Sign out).
     */
    READY_NO_SIGN_IN,

    /** A chat with it is connected now. */
    RUNNING,
}

/**
 * [ExternalAgents.create] refused the chat: the agent isn't known (a custom agent removed meanwhile), the project
 * isn't linked to the machine asked for, or that machine is gone. An [IllegalArgumentException] as before, so callers that catch that still do.
 */
class AgentRefusedException(message: String) : IllegalArgumentException(message)

/** An external-agent chat in a list: its title, its agent, and where it runs ([hostId] null: the phone). */
data class ExternalChatInfo(
    val id: String,
    val title: String,
    val projectId: String?,
    val agentId: String,
    val hostId: String?,
    val updatedAt: Long,
    /** The session's folder, absolute, as the agent sees it. */
    val cwd: String = "",
) {
    companion object {
        internal fun of(row: ExternalAgentChatRow) = ExternalChatInfo(row.conversationId, row.title, row.projectId, row.agentId, row.hostId, row.updatedAt, row.cwd)
    }
}

/**
 * What an external-agent chat's agent is doing now, for the chat lists (docs/design/unified-agent-chats.md):
 * [working] on a turn, or [asking] the user something (a permission question, or a sign-in a waiting message needs).
 */
data class ExternalActivity(val working: Boolean, val asking: Boolean) {
    companion object {
        /** [state] as the lists show it; null when the agent is idle and needs nothing. A turn cut by a drop works until reconnecting ends. */
        fun of(state: ExternalChatState): ExternalActivity? {
            val asking = state.permissions.isNotEmpty() || state.questions.any { it.waiting } || (state.phase is ExternalPhase.SignIn && state.queued != null)
            return ExternalActivity(state.working || (state.reconnecting && state.cutOff != null), asking).takeIf { it.working || it.asking }
        }
    }
}

/** An install in progress or just finished: the step it's on (1-based) and the end of its output. */
data class AgentInstall(
    val agentId: String,
    val step: Int,
    val total: Int,
    val log: String,
    val result: Result? = null,
    /** Once done: whether the agent is signed in already (its check), null when it can't tell or has no check. */
    val signedIn: Boolean? = null,
    /** The install script's exit code once it ended; null while it runs, and when it never started. */
    val exitCode: Int? = null,
    /** The SSH machine it runs on ([MachineAgents.install]); null: Locus's Linux. */
    val hostId: String? = null,
    /** It was stopped, but the machine didn't confirm that nothing of it still runs. */
    val mayStillRun: Boolean = false,
) {
    enum class Result { DONE, FAILED, CANCELLED, LINUX_MISSING }

    val running: Boolean get() = result == null
}

/**
 * External agents (docs/design/external-agents.md): the catalog with the user's custom agents, their
 * state in Locus's Linux, installs, and the chats with them. One [ExternalAgentSession] per open chat.
 */
// The Agents screen's one entry point: catalog, install, sign-in state and chats share the status map and the
// session table, so splitting them would mean several singletons that must stay in step.
@Suppress("TooManyFunctions")
@Singleton
class ExternalAgents @Inject constructor(
    private val linux: LinuxEnvironment,
    private val ssh: SshService,
    private val settings: SettingsRepository,
    private val projects: ProjectRepository,
    private val conversations: ConversationDao,
    private val dao: ExternalAgentChatDao,
    private val workspace: Workspace,
    changes: ChangeRepository,
    private val runs: ExternalRuns,
    /** Signing agents in on the phone, and checking whether they are. */
    val signIns: AgentSignIns,
    /** Each agent's plan quota, read with its own tools on the phone (docs/design/external-agents.md, "Plan quota"). */
    val quotas: AgentQuotas,
    @param:ApplicationScope private val scope: CoroutineScope,
    /** Turning an empty Locus chat into an agent's and back, under its write lock (docs/design/unified-agent-chats.md). */
    private val chatRepository: dev.locus.core.data.repository.ConversationRepository,
    /** Each chat's queued messages, kept across a restart (docs/design/external-agents.md, "Queued messages"). */
    private val queues: ExternalQueueStore,
    /** Names agent chats (docs/design/external-agents.md, "Titles"). */
    private val titles: AgentChatTitles,
    /** Each turn's receipt and reported cost (docs/design/external-agents.md, "After a turn"). */
    val turnLog: AgentTurns,
    /** The full text of items shortened for storage (docs/design/external-agents.md, "Storage"). */
    fullTexts: ExternalFullTexts,
    /** The phone's default-network switches: an SSH agent's link is checked after each (docs/design/external-agents.md, "When the SSH connection drops"). */
    private val networkSwitches: dev.locus.core.llm.NetworkSwitches,
    /** The runs of agents that outlive their SSH connection (docs/design/external-agents.md, "Keeping the turn alive"). */
    private val keptRuns: KeptStore,
    /** Agents on the user's SSH machines: their state there, and setting them up (docs/design/external-agents.md, "Where an agent runs"). */
    val machines: MachineAgents,
) {
    /** Transcripts stored within their cap, and their full texts. */
    private val transcripts = ExternalTranscriptRows(dao, fullTexts, scope)

    /** Stores a chat's going on elsewhere ([AgentMoves]). */
    internal val handover = ChatHandover(dao, conversations, projects, settings, transcripts)

    /** The work around each chat's turns: title, receipt, project recency. */
    private val extras = AgentChatExtras(titles, turnLog, projects, conversations, scope)

    private val kept = KeptChats(keptRuns, transcripts)

    /** Starts agents' programs; a fake in tests. */
    internal var launcher: ExternalLauncher = AgentLauncher(linux, ssh, KeptOverSsh(ssh, keptRuns, networkSwitches.generation, scope, { dev.locus.core.model.AgentAwayLimit.of(settings.current().agentAwayHours) }))
    private val files: ExternalFiles = ProjectFiles(workspace, changes)
    private val terminals: TerminalStarter = LinuxTerminalStarter(linux)
    private val media: ExternalMediaSink = WorkspaceMediaSink(workspace)
    private val agentFiles = AgentFileResolver(workspace, LinuxPaths(linux.systemRoot, workspace.base, linux.tempRoot))

    /** [file] from chat [chatId]'s agent as the chat shows it (saved, in the phone's Linux, or on the SSH machine). */
    suspend fun fileView(chatId: String, file: ExternalFile, onPhone: Boolean): ExternalFileView =
        withContext(Dispatchers.IO) { agentFiles.resolve(chatId, file, onPhone) }

    /**
     * The project files a message names ([paths], relative to the session's folder [where]) as prompt blocks:
     * the text itself (an embedded resource) for a small text file when the agent takes those ([embed]),
     * else a link to it (resource_link), each with how the user's bubble shows it. Names that aren't files are skipped.
     */
    suspend fun mentionBlocks(where: ExternalWhere.Phone, paths: List<String>, embed: Boolean): List<Pair<AcpPromptBlock, ExternalAttachment>> =
        withContext(Dispatchers.IO) {
            paths.mapNotNull { rel ->
                val stored = if (where.folder.isEmpty()) rel else "${where.folder}/$rel"
                val file = runCatching { workspace.resolveStored(stored) }.getOrNull()?.takeIf { it.isFile } ?: return@mapNotNull null
                val guest = "${ProjectFiles.GUEST_ROOT}/${workspace.stored(file)}"
                val mime = ExternalFile.guessMime(file.name)
                // Capped as it's read: the file may have grown since its size was looked at (#597).
                val text = if (embed && file.length() <= MAX_EMBED) {
                    runCatching { workspace.readBytes(file, MAX_EMBED.toInt() + 1) }.getOrNull()
                        ?.takeIf { it.size <= MAX_EMBED }?.decodeToString()?.takeIf { '\u0000' !in it }
                } else {
                    null
                }
                val uri = "file://$guest"
                val block = if (text != null) AcpPromptBlock.Resource(uri, text, mime) else AcpPromptBlock.Link(uri, file.name, mime, file.length())
                block to ExternalAttachment(file.name, guest, mime, image = false, size = file.length())
            }
        }

    /**
     * A picture the user attached ([path], Locus's copy) as an image block; null when it can't be read, or only through
     * a link (#597).
     */
    suspend fun pictureBlock(path: String, mimeType: String): AcpPromptBlock.Image? = withContext(Dispatchers.IO) {
        dev.locus.core.data.repository.AttachmentFiles(workspace).read(java.io.File(path), WorkspaceMediaSink.MAX_BYTES)
            ?.let { AcpPromptBlock.Image(java.util.Base64.getEncoder().encodeToString(it), mimeType) }
    }

    /** A file the agent's reply names by [path] in its text. */
    suspend fun fileView(chatId: String, path: String, name: String, onPhone: Boolean): ExternalFileView =
        withContext(Dispatchers.IO) { agentFiles.resolve(chatId, path, name, null, stored = false, onPhone = onPhone) }
    private val sessions = ConcurrentHashMap<String, ExternalAgentSession>()
    private val sessionLock = Mutex()

    /** [sessions] as a flow, for [activity]. */
    private val opened = MutableStateFlow<Map<String, ExternalAgentSession>>(emptyMap())

    /**
     * What each open chat's agent is doing, by chat id, for home's rows and project counts: only chats whose
     * agent works or waits for the user. A turn counts as working from [ExternalRuns] too.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activity: Flow<Map<String, ExternalActivity>> = opened.flatMapLatest { open ->
        if (open.isEmpty()) {
            flowOf(emptyMap())
        } else {
            combine(open.map { (id, session) -> session.state.map { id to ExternalActivity.of(it) }.distinctUntilChanged() }) { pairs ->
                pairs.mapNotNull { (id, a) -> a?.let { id to it } }.toMap()
            }
        }
    }.combine(runs.active) { bySession, busy ->
        bySession + busy.associateWith { id -> bySession[id]?.copy(working = true) ?: ExternalActivity(working = true, asking = false) }
    }.distinctUntilChanged()

    /**
     * What each open agent chat asks of the user now, by chat id: its permission requests, its questions, and a sign-in
     * its waiting message needs. Only chats that ask something; the one "needs you" list reads it
     * ([dev.locus.core.data.attention.AttentionList]).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val asks: Flow<Map<String, dev.locus.core.data.attention.AgentAsks>> = opened.flatMapLatest { open ->
        if (open.isEmpty()) {
            flowOf(emptyMap())
        } else {
            combine(open.map { (id, session) -> session.state.map { id to asksOf(session.spec.name, it) }.distinctUntilChanged() }) { pairs ->
                pairs.filter { it.second.any }.toMap()
            }
        }
    }.distinctUntilChanged()

    /** Each open chat's agent name with what tells how its turn ends ([dev.locus.core.data.attention.TurnSnapshot]), by chat id. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val turns: Flow<Map<String, Pair<String, dev.locus.core.data.attention.TurnSnapshot>>> = opened.flatMapLatest { open ->
        if (open.isEmpty()) {
            flowOf(emptyMap())
        } else {
            combine(open.map { (id, session) -> session.state.map { id to (session.spec.name to dev.locus.core.data.attention.TurnSnapshot.of(it)) }.distinctUntilChanged() }) { it.toMap() }
        }
    }.distinctUntilChanged()

    /**
     * The user's answer to chat [chatId]'s permission request [id] from outside the chat (a notification, Telegram):
     * false when the chat's session is gone or the request no longer waits.
     */
    fun answerPermission(chatId: String, id: Long, optionId: String?): Boolean = sessions[chatId]?.answer(id, optionId) ?: false

    /** Chat [chatId]'s permission request [id] while it waits; null when it doesn't (or the chat's session is gone). */
    fun permission(chatId: String, id: Long): ExternalPermission? = sessions[chatId]?.state?.value?.permissions?.firstOrNull { it.id == id }

    /** Chat [chatId]'s question [id] while it waits; null when it doesn't (or the chat's session is gone). */
    fun question(chatId: String, id: Long): ExternalQuestion? = sessions[chatId]?.state?.value?.questions?.firstOrNull { it.id == id && it.waiting }

    /** The user's [answer] to chat [chatId]'s question [id] from outside the chat; false when it no longer waits. */
    fun answerQuestion(chatId: String, id: Long, answer: AcpElicitAnswer): Boolean = sessions[chatId]?.answerQuestion(id, answer) ?: false

    /** Built-in agents, then the user's own. */
    val agents: Flow<List<ExternalAgentSpec>> = settings.settings.map { s -> AgentCatalog.builtIn + s.customAgents.map(ExternalAgentSpec::custom) }

    /** Every external-agent chat, most recent first. */
    val chats: Flow<List<ExternalChatInfo>> = dao.observeRows().map { rows -> rows.map(ExternalChatInfo::of) }

    private val installed = MutableStateFlow<Set<String>?>(null)

    /** Each installed agent's sign-in in Locus's Linux by [ExternalAgentSpec.credentialCheck]: true, false, or null (can't tell). */
    private val signedIn = MutableStateFlow<Map<String, Boolean?>>(emptyMap())
    /** Agents whose sign-in check is running; one with no earlier answer shows Checking meanwhile. */
    private val checking = MutableStateFlow<Set<String>>(emptySet())
    private val refreshing = Mutex()
    /** A refresh asked for while one ran (a sign-in that just finished, say): it runs once that one ends. */
    @Volatile private var again = false
    private val outcomes = MutableStateFlow<Map<String, AgentPhoneStatus>>(emptyMap())
    private val _running = MutableStateFlow<Set<String>>(emptySet())

    /** Each agent's state on the phone, from the last [refresh] and the chats since. */
    val statuses: Flow<Map<String, AgentPhoneStatus>> = combine(
        combine(agents, installed, ::Pair),
        outcomes,
        _running,
        linux.status,
        combine(signedIn, checking, ::Pair),
    ) { (list, found), outcome, running, linuxStatus, (signed, busy) ->
        list.associate { a -> a.id to statusOf(a, linuxStatus == LinuxStatus.Ready, a.id in running, found, signed[a.id], outcome[a.id], a.id in busy) }
    }

    /**
     * The agents known to be signed in on the phone: [AgentPhoneStatus.READY] as [statuses] reads them with no chat
     * connected, so one stays signed in while a chat with it runs ([AgentPhoneStatus.RUNNING] says nothing about it).
     */
    val signedInAgents: Flow<Set<String>> = combine(
        combine(agents, installed, ::Pair),
        outcomes,
        linux.status,
        combine(signedIn, checking, ::Pair),
    ) { (list, found), outcome, linuxStatus, (signed, busy) ->
        list.filter { a ->
            statusOf(a, linuxStatus == LinuxStatus.Ready, running = false, found, signed[a.id], outcome[a.id], a.id in busy) == AgentPhoneStatus.READY
        }.mapTo(HashSet()) { it.id }
    }

    private val _install = MutableStateFlow<AgentInstall?>(null)
    val install: StateFlow<AgentInstall?> = _install.asStateFlow()
    private var installJob: Job? = null

    /**
     * Looks again which agents' programs are in Locus's Linux, then whether each is signed in. The list shows
     * what's installed as soon as that's known; the sign-in checks then run side by side ([checkAll]), and
     * an agent keeps its last answer while it's checked again. A refresh asked for meanwhile runs after.
     */
    fun refresh() {
        scope.launch {
            if (!linux.isInstalled) return@launch
            if (!refreshing.tryLock()) {
                again = true
                return@launch
            }
            try {
                val list = AgentCatalog.builtIn + settings.current().customAgents.map(ExternalAgentSpec::custom)
                val binaries = list.filter { it.runsOnPhone }.map { it.binary }.filter { SAFE_NAME.matches(it) }.distinct()
                val script = binaries.joinToString("; ") { "command -v '$it' >/dev/null 2>&1 && echo '$it'" } + "; true"
                val found = runCatching { linux.run(script, timeoutMs = 30_000, maxChars = 4_000) }.getOrNull()
                    // The script ends in `true`: a time-out or an error is Linux not answering, not every agent gone. Keep the last answer.
                    ?.takeIf { !it.timedOut && it.exitCode == 0 }?.output ?: return@launch
                val present = found.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                val toCheck = list.filter { it.binary in present && it.credentialCheck != null }
                checking.value = toCheck.map { it.id }.toSet()
                installed.value = present
                // Whether each installed agent is signed in: its own sign-in file, nothing read from it. A check that answered
                // is newer than what a chat once saw ("asked to sign in"): that would otherwise outlive a sign-in in the terminal,
                // or a -32000 that wasn't about signing in, and keep the list on Needs sign-in.
                val signed = checkAll(toCheck)
                // Agents no longer installed (or no longer checked) drop their old answer.
                signedIn.value = signed
                // Then their plans, one at a time and only as often as each allows: those installed and not known to be signed out.
                quotas.refreshAll(list.filter { it.binary in present && it.credentialCheck != null && signed[it.id] != false })
            } finally {
                checking.value = emptySet()
                refreshing.unlock()
                // However this look ended.
                if (again) {
                    again = false
                    refresh()
                }
            }
        }
    }

    /** When [refreshIfStale] last looked. */
    @Volatile private var lastLook = 0L

    /**
     * [refresh] for the model sheet's Coding agents (docs/design/unified-agent-chats.md), which opens often: at most
     * once a minute, and (as [refresh]) only once Linux is installed. Between looks the sheet shows the last answers.
     */
    fun refreshIfStale(now: Long = System.currentTimeMillis()) {
        if (now - lastLook < STALE_MS && lastLook != 0L) return
        lastLook = now
        refresh()
    }

    /**
     * [specs]' sign-in checks, each in its own Linux run and all at once, so each row updates as its own answer
     * comes: one after another they took as long as all of them together (15 s and more on a phone, where
     * `agy usage` and `opencode auth list` take 6 s or so each); now a file check answers at once.
     */
    private suspend fun checkAll(specs: List<ExternalAgentSpec>): Map<String, Boolean?> = coroutineScope {
        specs.map { spec ->
            async {
                val answer = signIns.signedIn(spec)
                // An agent that needs no sign-in, found not signed in, keeps a chat's "sign in" (its free models ran out): the check
                // says nothing new about that.
                val keep = spec.signInOptional && answer == false && outcomes.value[spec.id] == AgentPhoneStatus.NEEDS_SIGN_IN
                if (answer != null && !keep) outcomes.update { o -> fresh(o, mapOf(spec.id to answer)) }
                signedIn.update { it + (spec.id to answer) }
                checking.update { it - spec.id }
                spec.id to answer
            }
        }.awaitAll().toMap()
    }

    init {
        // A sign-in that finished (or a sign-out) changes the list's status: look again, and forget the old "asked to sign in".
        scope.launch {
            signIns.changes.collect { n ->
                if (n == 0) return@collect
                signIns.current.value?.takeIf { it.phase == AgentSignIn.Phase.SignedIn }?.let { done ->
                    val host = done.hostId
                    if (host == null) outcomes.update { it - done.agentId } else machines.check(done.agentId, host, force = true)
                }
                refresh()
            }
        }
    }

    /** Reads [agentId]'s plan on the phone when its policy allows; [force]: the user tapped Refresh. */
    fun refreshQuota(agentId: String, force: Boolean = false) {
        scope.launch {
            val spec = AgentCatalog.find(agentId, settings.current().customAgents) ?: return@launch
            if (linux.isInstalled && spec.runsOnPhone) quotas.refresh(spec, force)
        }
    }

    /** Starts signing [agentId] in on the phone, or on SSH machine [hostId] for a chat in [projectId] ([AgentSignIns]). */
    fun signIn(agentId: String, hostId: String? = null, projectId: String? = null) {
        scope.launch {
            val spec = AgentCatalog.find(agentId, settings.current().customAgents) ?: return@launch
            signIns.start(spec, hostId?.let { machines.login(it, projectId) })
        }
    }

    /** Signs [agentId] out on the phone with the vendor's own command (or by removing its sign-in file); true when it's gone. */
    suspend fun signOut(agentId: String): Boolean {
        val spec = AgentCatalog.find(agentId, settings.current().customAgents) ?: return false
        outcomes.update { it - agentId }
        return signIns.signOut(spec)
    }

    /**
     * Whether [spec] is signed in where [where] runs it: in Locus's Linux, or on the machine (asked over
     * SSH only after the agent stopped answering, to tell a missing sign-in from a broken agent).
     */
    private suspend fun signedIn(spec: ExternalAgentSpec, where: ExternalWhere): Boolean? {
        return when (where) {
            is ExternalWhere.Phone -> signIns.signedIn(spec)
            is ExternalWhere.Ssh -> spec.machineCheck?.let { ssh.signedIn(where, it) }
        }
    }

    /**
     * The Linux install notice (docs/design/linux-setup.md, "Consent") before an agent's install, which
     * downloads its npm package and what it needs: the agent's id while it's showing. Accepted once per
     * notice version, shared with Linux's own install, so someone who set up Linux before the notice
     * existed reads it before their first agent install.
     */
    private val installConsent = dev.locus.core.data.linux.LinuxConsentGate<String>(settings, scope)
    val installConsentAsking: StateFlow<String?> = installConsent.asking

    fun acceptInstallConsent() = installConsent.accept()

    fun dismissInstallConsent() = installConsent.dismiss()

    /**
     * Installs [agentId] in Locus's Linux with its documented steps ([ExternalAgentSpec.phoneInstall]), after the install notice.
     * Does nothing for an agent with no steps, one with no build for this phone included ([ExternalAgentSpec.phoneWithdrawn]).
     */
    fun install(agentId: String) {
        val spec = AgentCatalog.builtIn.firstOrNull { it.id == agentId }
        if (installJob?.isActive == true || spec?.installScript() == null) return
        installConsent.run(agentId) { startInstall(spec) }
    }

    private fun startInstall(spec: ExternalAgentSpec) {
        val agentId = spec.id
        val script = spec.installScript()
        if (installJob?.isActive == true || script == null) return
        val total = spec.phoneInstall.orEmpty().size
        _install.value = AgentInstall(agentId, 1, total, "")
        // Kept alive by the foreground service like a turn or a sign-in: an install takes minutes, and Locus may go
        // to the background meanwhile ("finished" then says when it's done, RunFinishedWatch).
        val busyKey = INSTALL_KEY + agentId
        runs.busy(busyKey, true)
        installJob = scope.launch {
            try {
                installAndCheck(agentId, spec, script, total)
            } finally {
                runs.busy(busyKey, false)
            }
        }
    }

    private suspend fun installAndCheck(agentId: String, spec: ExternalAgentSpec, script: String, total: Int) {
        // runCatching: any failure of the install (the shell, its streams) is shown as a failed install with its message.
        val result = runCatching { spec.inLinux { runInstall(agentId, script, total) } }.getOrElse { e ->
            when (e) {
                is CancellationException -> {
                    _install.update { it?.copy(result = AgentInstall.Result.CANCELLED) }
                    throw e
                }
                is LinuxNotInstalledException -> AgentInstall.Result.LINUX_MISSING
                else -> {
                    _install.update { it?.copy(log = (it.log + "\n" + (e.message ?: "")).trim()) }
                    AgentInstall.Result.FAILED
                }
            }
        }
        // Whether it's signed in already (a sign-in kept from before), so the sheet offers Sign in or Start chat, and the
        // list shows Needs sign-in rather than Installed: asked before the sheet says Done.
        var signed: Boolean? = null
        try {
            if (result == AgentInstall.Result.DONE) signed = signIns.signedIn(spec)
        } finally {
            // Cancelled while it was asked: the install is done all the same.
            _install.update { it?.copy(result = result, signedIn = signed) }
        }
        refresh()
    }

    fun cancelInstall() {
        installJob?.cancel()
    }

    fun dismissInstall() {
        if (_install.value?.running != true) _install.value = null
    }

    /** Starts and stops an install's program in Locus's Linux; a fake in tests. */
    internal class InstallPrograms(val start: suspend (String) -> Process, val stop: suspend (Process) -> Unit)

    internal var installs = InstallPrograms({ linux.startPiped(it, emptyMap()) }, { linux.stopPiped(it) })

    private suspend fun runInstall(agentId: String, script: String, total: Int): AgentInstall.Result {
        val process = installs.start(script)
        val log = InstallLog { line ->
            when {
                line.startsWith(ExternalAgentSpec.STEP_MARK) -> {
                    line.removePrefix(ExternalAgentSpec.STEP_MARK).trim().toIntOrNull()?.let { n -> _install.update { it?.copy(step = n.coerceIn(1, total)) } }
                    false
                }
                else -> !line.startsWith(ExternalAgentSpec.DONE_MARK)
            }
        }
        try {
            // The reads block: Cancel stops the program, which ends them (#533).
            val code = PipedLife.readStoppable(stop = { installs.stop(process) }) {
                runCatching { process.outputStream.close() }
                coroutineScope {
                    // Read as it comes, not line by line: a progress line rewritten with \r shows its latest state ([InstallLog]).
                    val streams = listOf(process.inputStream, process.errorStream).mapIndexed { i, stream ->
                        async {
                            stream.reader(Charsets.UTF_8).use { reader ->
                                val chunk = CharArray(BUFFER)
                                while (true) {
                                    val n = reader.read(chunk)
                                    if (n < 0) break
                                    log.feed(i, String(chunk, 0, n))
                                    _install.update { it?.copy(log = log.text()) }
                                }
                            }
                        }
                    }
                    streams.forEach { it.await() }
                }
                log.close()
                _install.update { it?.copy(log = log.text()) }
                process.waitFor()
            }
            _install.update { it?.copy(exitCode = code) }
            return if (code == 0) AgentInstall.Result.DONE.also { outcomes.update { o -> o - agentId } } else AgentInstall.Result.FAILED
        } finally {
            withContext(NonCancellable) { installs.stop(process) }
        }
    }

    /**
     * A new chat with [agentId] in [projectId]'s folder (or the whole workspace), on the phone or, with
     * [hostId], on that machine: in [folder] there, or without one the folder the project is linked to. Returns its id.
     */
    suspend fun create(agentId: String, projectId: String?, hostId: String?, sessionId: String? = null, title: String? = null, folder: String? = null): String {
        val s = settings.current()
        val spec = AgentCatalog.find(agentId, s.customAgents) ?: throw AgentRefusedException("Unknown agent $agentId")
        val project = projects.get(projectId)
        val cwd = AgentPlace(hostId, folder).sessionFolder(s, projectId, project?.folder)
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        conversations.upsert(
            ConversationEntity(
                id = id,
                title = title?.let(AgentTitles::clean) ?: spec.name,
                providerId = null,
                systemPrompt = "",
                createdAt = now,
                updatedAt = now,
                hidden = true,
                agentType = Conversation.EXTERNAL_AGENT,
                projectId = project?.id,
            ),
        )
        // A title given here (the agent's session list, the home composer's first line) is Locus's: a better one may replace it.
        val transcript = ExternalTranscript(titles = ExternalTitles(auto = title?.let(AgentTitles::clean) ?: spec.name))
        dao.upsert(ExternalAgentChatEntity(id, agentId, hostId, cwd, sessionId, transcript.encode(), now, now))
        // The project sorts as recent, as it does when a Locus chat starts in it.
        project?.let { projects.touch(it.id) }
        return id
    }

    /**
     * Turns empty Locus chat [chatId] into a chat with [agentId] in place, in its project's folder on the phone or,
     * with [hostId], on that machine in [folder] or the folder the project is linked to (docs/design/unified-agent-chats.md,
     * "Picking an agent"). Refused for an unknown agent, a machine that's gone or has no folder for it, and anything
     * [dev.locus.core.data.repository.ConversationRepository.adoptForAgent] refuses.
     */
    suspend fun adopt(chatId: String, agentId: String, hostId: String?, folder: String? = null): dev.locus.core.data.repository.ConversationRepository.Adoption {
        val s = settings.current()
        if (AgentCatalog.find(agentId, s.customAgents) == null) return dev.locus.core.data.repository.ConversationRepository.Adoption.REFUSED
        return chatRepository.adoptForAgent(chatId) { chat ->
            val phoneFolder = projects.get(chat.projectId)?.folder
            val cwd = try {
                AgentPlace(hostId, folder).sessionFolder(s, chat.projectId, phoneFolder)
            } catch (_: AgentRefusedException) {
                null
            }
            val now = System.currentTimeMillis()
            cwd?.let { ExternalAgentChatEntity(chatId, agentId, hostId, it, null, ExternalTranscript().encode(), now, now) }
        }
    }

    /**
     * Gives chat [chatId] back to Locus while the user hasn't written to its agent (an agent picked by mistake): its
     * agent stops and its row goes. False when it can't ([dev.locus.core.data.repository.ConversationRepository.unadoptAgent]).
     */
    suspend fun unadopt(chatId: String): Boolean {
        // A message on its way (queued for a sign-in, or being sent) counts as written.
        val given = sessions[chatId]?.state?.value?.sentSomething != true && chatRepository.unadoptAgent(chatId)
        if (given) {
            sessions.remove(chatId)?.dispose()
            leaving.remove(chatId)?.cancel()
            opened.value = sessions.toMap()
            runs.busy(chatId, false)
            transcripts.forget(chatId)
        }
        return given
    }

    /**
     * A new chat with [agentId] whose first message is [text] with [attachments] (Locus's copies in the workspace):
     * pictures go as pictures, other files as links to them. For the home composer (docs/design/unified-agent-chats.md),
     * in [place]: the phone's whole workspace, or a machine's folder. The message waits for the agent to start, and for
     * a sign-in it needs. Files for a machine are uploaded by the chat once it's open ([takeFirst]): that takes a
     * connection, and what couldn't go is said there.
     */
    suspend fun startWith(agentId: String, text: String, attachments: List<dev.locus.core.model.Part.Attachment>, place: AgentPlace = AgentPlace.PHONE): String {
        val title = text.trim().lineSequence().firstOrNull()?.takeIf { it.isNotBlank() } ?: attachments.firstOrNull()?.name
        val id = create(agentId, projectId = null, hostId = place.hostId, title = title, folder = place.folder)
        if (place.hostId != null && attachments.isNotEmpty()) {
            firsts[id] = FirstMessage(text.trim(), attachments)
        } else {
            open(id)?.let { session ->
                val sent = homeBlocks(workspace, attachments)
                session.send(text.trim(), sent.map { it.first }, sent.map { it.second })
            }
        }
        return id
    }

    private val firsts = ConcurrentHashMap<String, FirstMessage>()

    /** The message chat [chatId] was started with and still has to send, once. */
    fun takeFirst(chatId: String): FirstMessage? = firsts.remove(chatId)

    /** The chat's session, made from what's stored the first time it's asked for; null when the chat is gone. */
    suspend fun open(chatId: String): ExternalAgentSession? = sessionLock.withLock {
        // Back in the chat before its agent was stopped: it keeps running.
        leaving.remove(chatId)?.cancel()
        sessions[chatId]?.let { return@withLock it }
        transcripts.sweepOnce { withContext(Dispatchers.IO) { agentFiles.sweep { id -> conversations.get(id) != null } } }
        val row = transcripts.row(chatId) ?: return@withLock null
        val s = settings.current()
        val spec = AgentCatalog.find(row.agentId, s.customAgents) ?: return@withLock null
        val where = row.where(s.sshHosts)
        val projectId = conversations.get(chatId)?.projectId
        // Unreadable: the chat shows as not found rather than opening empty and saving that over it.
        val initial = transcripts.initial(chatId, row) ?: return@withLock null
        val session = ExternalAgentSession(
            chatId = chatId,
            spec = spec,
            where = where,
            initial = initial,
            sessionId = row.acpSessionId,
            launcher = launcher,
            store = Store(),
            files = if (where is ExternalWhere.Phone) files else null,
            parent = scope,
            onBusy = { on ->
                runs.busy(chatId, on)
                // A turn on the phone moved the plan's windows; over SSH it may be another account's.
                if (!on && where is ExternalWhere.Phone) quotas.afterTurn(spec)
            },
            onQuota = { signal -> if (where is ExternalWhere.Phone) quotas.onSignal(spec.id, chatId, signal) },
            signedIn = { signedIn(spec, where) },
            // Terminals only on the phone, where the folder is Locus's to guard; the project's command rules apply as to Locus's own.
            terminalStarter = if (where is ExternalWhere.Phone) terminals else null,
            blockReason = { line -> commandBlock(projectId, line) },
            media = media,
            initialQueue = queues.load(chatId),
            events = extras,
            networkSwitches = networkSwitches.generation,
            savedRun = kept.of(chatId, initial),
        )
        extras.watch(session)
        sessions[chatId] = session
        opened.value = sessions.toMap()
        if (where is ExternalWhere.Phone) watch(spec.id, session)
        if (where is ExternalWhere.Ssh) session.launchWhileOpen { session.state.map { it.phase }.distinctUntilChanged().collect { machines.saw(spec, where.hostId, it) } }
        session
    }

    /** The file with the full text of [chatId]'s item shortened as [shortened], when it's still on the phone. */
    suspend fun fullText(chatId: String, shortened: ExternalShortened): java.io.File? = transcripts.fullText(chatId, shortened)

    /**
     * The chat screen opened: its session as [open] gives it (the saved transcript, there before anything starts),
     * with its agent starting in the background ([ExternalAgentSession.connectOnOpen]).
     */
    suspend fun show(chatId: String): ExternalAgentSession? {
        screens.merge(chatId, 1, Int::plus)
        return open(chatId)?.also { it.connectOnOpen() }
    }

    /** Chats [show]n and not [left] yet, with how many screens each has: one may open before the one it replaces closes. */
    private val screens = ConcurrentHashMap<String, Int>()

    /** The chat screen closed: the agent stops now if it's idle, or when its turn ends; the session goes a while later ([release]). */
    fun left(chatId: String) {
        screens.computeIfPresent(chatId) { _, n -> (n - 1).takeIf { it > 0 } }
        val session = sessions[chatId] ?: return
        leaving[chatId]?.cancel()
        leaving[chatId] = scope.launch {
            // Reconnecting with nothing to pick up or send stops now; with a cut turn it goes on, and closes once that's saved.
            session.leaving()
            // A message waiting for a sign-in doesn't keep the agent: it starts again after the sign-in.
            session.state.first { !it.working && it.permissions.isEmpty() && it.questions.none { q -> q.waiting } && (it.queued == null || it.phase is ExternalPhase.SignIn) && !it.connecting }
            session.close()
            delay(RELEASE_AFTER)
            release(chatId, session)
            leaving.remove(chatId, coroutineContext[Job])
        }
    }

    /**
     * Lets go of closed chat [chatId]'s [session], with its transcript in memory: the chat opens again from what's stored.
     * Not while something of it is only here ([ExternalAgentSession.rests]), a screen shows it or it's moving elsewhere.
     */
    private suspend fun release(chatId: String, session: ExternalAgentSession) = sessionLock.withLock {
        val wanted = screens.containsKey(chatId) || AgentMoves.busyKey(chatId) in runs.active.value
        if (!wanted && session.rests && sessions.remove(chatId, session)) {
            opened.value = sessions.toMap()
            session.release()
        }
    }

    /** Chats whose screen closed, waiting for their agent to be idle to stop it ([left]). */
    private val leaving = ConcurrentHashMap<String, Job>()

    /**
     * The chat's transcript as it stands, for an export from the chat list: its open session's, else what's stored.
     * Opens nothing and starts no agent; null when the chat is gone or its transcript can't be read.
     */
    suspend fun transcript(chatId: String): ExternalTranscript? =
        sessions[chatId]?.state?.value?.transcript ?: transcripts.row(chatId)?.let { transcripts.read(chatId, it.transcript) }

    /** Deletes the chat: stops its agent, then its rows (the transcript goes with the conversation) and its copies of Linux files. */
    suspend fun delete(chatId: String) = sessionLock.withLock {
        // Under the sessions' lock: an [open] of this chat (its screen, a notification's tap) can't make a session for it
        // mid-delete and start its agent again.
        leaving.remove(chatId)?.cancel()
        // Out of the open sessions before it stops, so its stopping isn't taken for a turn that ended (a "finished" notice).
        val session = sessions.remove(chatId)
        opened.value = sessions.toMap()
        session?.dispose() ?: kept.stop(chatId, launcher)
        queues.save(chatId, emptyList())
        keptRuns.save(chatId, 0, null)
        runs.busy(chatId, false)
        conversations.delete(chatId)
        transcripts.forget(chatId) { agentFiles.forget(chatId) }
    }


    /** Why [projectId]'s "before a command" rules refuse [line], as they would Locus's own run_command; null when none does. */
    private suspend fun commandBlock(projectId: String?, line: String): String? {
        val rules = projectId?.let { settings.current().projectRules[it] }.orEmpty()
        if (rules.isEmpty()) return null
        return dev.locus.core.agent.RuleHooks.blockReason(rules, "run_command", kotlinx.serialization.json.buildJsonObject { put("command", kotlinx.serialization.json.JsonPrimitive(line)) })
    }

    /**
     * A chat that goes on with the agent's earlier session [sessionId] (picked from its list), with the same
     * agent, place and folder as [fromChatId]: opening it loads the session and its replay becomes the
     * transcript. Returns the new chat's id; an existing chat with that session is returned instead.
     */
    suspend fun openSession(fromChatId: String, sessionId: String, title: String?): String? {
        val from = dao.head(fromChatId) ?: return null
        return openSession(from.agentId, conversations.get(fromChatId)?.projectId, from.hostId, sessionId, title, from.cwd.takeIf { from.hostId != null })
    }

    /** A chat that goes on with [agentId]'s earlier session [sessionId] in [projectId]'s folder ([hostId] null: the phone), or in [folder] on a machine. */
    suspend fun openSession(agentId: String, projectId: String?, hostId: String?, sessionId: String, title: String?, folder: String? = null): String =
        dao.findBySession(agentId, hostId, sessionId) ?: create(agentId, projectId, hostId, sessionId, title, folder)

    /**
     * [agentId]'s earlier sessions in [projectId]'s folder on the phone (or the whole workspace), asked of a
     * short run of the agent started for it (session/list), for the agent's sheet. Throws when it doesn't
     * start or can't list sessions.
     */
    suspend fun previousSessions(agentId: String, projectId: String?, cursor: String? = null): AcpSessionPage {
        val spec = AgentCatalog.find(agentId, settings.current().customAgents) ?: throw IllegalArgumentException("Unknown agent $agentId")
        val where = ExternalWhere.Phone(projects.get(projectId)?.folder.orEmpty())
        val run = CoroutineScope(scope.coroutineContext + kotlinx.coroutines.SupervisorJob())
        var client: AcpClient? = null
        try {
            val transport = AcpTimings.time(agentId, "list-spawn") { spec.inLinux { launcher.launch(spec.launchCommand(where), where, run) } }
            val c = AcpClient(transport, run, ListOnly, files = false, terminalAuth = false).also { client = it }
            c.start()
            val info = AcpTimings.time(agentId, "list-initialize") { c.initialize(LIST_TIMEOUT) }
            if (!info.listSessions) throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: session/list")
            val page = AcpTimings.time(agentId, "session/list", { p -> "sessions=${p.sessions.size}" }) { c.listSessions(where.cwd, cursor, LIST_TIMEOUT) }
            if (cursor == null) sessionLists[listKey(agentId, null, where.cwd)] = page
            titlesFrom(agentId, null, page)
            return page
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) { client?.let { runCatching { it.stop() } } }
            run.coroutineContext[Job]?.cancel()
        }
    }

    /**
     * The last first page of each agent's sessions by folder ([listKey]), so the sheet shows it at once while the agent
     * is asked again (starting it takes seconds on a phone). In memory: an app restart asks afresh.
     */
    private val sessionLists = ConcurrentHashMap<String, AcpSessionPage>()

    /** [agentId]'s sessions in [projectId]'s folder on the phone as last listed; null when never asked since Locus started. */
    suspend fun cachedSessions(agentId: String, projectId: String?): AcpSessionPage? =
        sessionLists[listKey(agentId, null, ExternalWhere.Phone(projects.get(projectId)?.folder.orEmpty()).cwd)]

    /** The sessions of [session]'s agent in its folder, as last listed. */
    fun cachedSessions(session: ExternalAgentSession): AcpSessionPage? = sessionLists[listKey(session)]

    /** [session]'s agent's earlier sessions ([ExternalAgentSession.listSessions]); the first page is kept for next time. */
    suspend fun sessionsOf(session: ExternalAgentSession, cursor: String? = null): AcpSessionPage =
        AcpTimings.time(session.chatId, "session/list", { p -> "sessions=${p.sessions.size}" }) { session.listSessions(cursor) }
            .also { if (cursor == null) sessionLists[listKey(session)] = it }
            .also { titlesFrom(session.spec.id, (session.where as? ExternalWhere.Ssh)?.hostId, it) }

    /** Deletes [session]'s agent's earlier session [sessionId] ([ExternalAgentSession.deleteSession]); the kept list forgets it. */
    suspend fun deleteSessionOf(session: ExternalAgentSession, sessionId: String) {
        AcpTimings.time(session.chatId, "session/delete") { session.deleteSession(sessionId) }
        sessionLists.computeIfPresent(listKey(session)) { _, page -> page.copy(sessions = page.sessions.filter { it.sessionId != sessionId }) }
    }

    /**
     * The titles the agent lists its sessions with name the chats that go on with them (docs/design/external-agents.md,
     * "Titles"), as its live title would: an open chat through its session, another from its stored transcript.
     */
    private suspend fun titlesFrom(agentId: String, hostId: String?, page: AcpSessionPage) {
        for (info in page.sessions.filter { !it.title.isNullOrBlank() }) {
            val title = info.title.orEmpty()
            val chatId = dao.findBySession(agentId, hostId, info.sessionId) ?: continue
            sessionLock.withLock {
                val open = sessions[chatId]
                if (open != null) {
                    titles.agentGave(open, title)
                } else {
                    val row = transcripts.row(chatId) ?: return@withLock
                    val spec = AgentCatalog.find(row.agentId, settings.current().customAgents) ?: return@withLock
                    // An unreadable transcript isn't renamed: storing the title would replace it.
                    val stored = transcripts.read(chatId, row.transcript) ?: return@withLock
                    titles.listedTitle(chatId, spec.name, stored, title)?.let { transcripts.store(chatId, it, row.updatedAt) }
                }
            }
        }
    }

    private fun listKey(session: ExternalAgentSession) = listKey(session.spec.id, (session.where as? ExternalWhere.Ssh)?.hostId, session.where.cwd)

    private fun listKey(agentId: String, hostId: String?, cwd: String) = "$agentId\u0000${hostId.orEmpty()}\u0000$cwd"

    /** Notes what a phone chat's agent did (asked to sign in, opened a session, is running) for the Agents screen. */
    private fun watch(agentId: String, session: ExternalAgentSession) {
        fun running(connected: Boolean) {
            val others = sessions.values.any { it !== session && it.spec.id == agentId && live(it.state.value.phase) }
            _running.update { set -> if (connected) set + agentId else if (!others) set - agentId else set }
        }
        session.launchWhileOpen {
            session.state.collect { s ->
                val phase = s.phase
                running(phase is ExternalPhase.Connecting || live(phase))
                when {
                    phase is ExternalPhase.SignIn -> outcomes.update { it + (agentId to AgentPhoneStatus.NEEDS_SIGN_IN) }
                    phase is ExternalPhase.Ready -> outcomes.update { it + (agentId to AgentPhoneStatus.READY) }
                    phase is ExternalPhase.Offline && phase.problem is ExternalProblem.NotInstalled -> installed.update { it?.minus(session.spec.binary) }
                }
            }
        }.invokeOnCompletion { running(false) }
    }

    private inner class Store : ExternalChatStore {
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
            val now = System.currentTimeMillis()
            transcripts.store(chatId, transcript, now)
            conversations.touch(chatId, now)
        }

        override suspend fun saveSession(chatId: String, sessionId: String?) = dao.setSession(chatId, sessionId, System.currentTimeMillis())

        override suspend fun saveQueue(chatId: String, queue: List<ExternalQueued>) = queues.save(chatId, queue)

        override suspend fun saveKept(chatId: String, number: Long, run: KeptRun?) = keptRuns.save(chatId, number, run)
    }

    companion object {
        private const val BUFFER = 4_096

        /**
         * How long a closed chat's session stays: coming back to it soon finds it as it was, and what follows a turn
         * (its notice, a title from the helper model) is done by then.
         */
        internal val RELEASE_AFTER = 2.minutes

        /** How long the model sheet's agent states count as fresh ([refreshIfStale]). */
        private const val STALE_MS = 60_000L

        /** Largest project file sent as its text (an embedded resource) rather than a link: 64 KB. */
        const val MAX_EMBED = 64L * 1024
        private val LIST_TIMEOUT = 45.seconds


        /** A program name Locus puts in a `command -v` line: no quoting surprises. */
        private val SAFE_NAME = Regex("[A-Za-z0-9._+-]+")

        /** An install's key in [ExternalRuns.active]: not a chat. */
        private const val INSTALL_KEY = "install:"

        private fun live(phase: ExternalPhase) = phase is ExternalPhase.Ready || phase is ExternalPhase.Working

        /** What [state] asks of the user, for [asks]. */
        internal fun asksOf(agent: String, state: ExternalChatState) = dev.locus.core.data.attention.AgentAsks(
            agent,
            state.permissions,
            state.questions,
            signIn = state.phase is ExternalPhase.SignIn && state.queued != null,
        )

        /** [outcomes] without those of agents whose sign-in check just answered (true or false): the check is newer. */
        internal fun fresh(outcomes: Map<String, AgentPhoneStatus>, signed: Map<String, Boolean?>): Map<String, AgentPhoneStatus> =
            outcomes - signed.filterValues { it != null }.keys

        /**
         * An agent's state on the phone from what's known of it ([statuses]). One with no build for this phone ([ExternalAgentSpec.phoneWithdrawn])
         * that isn't there, or has no Linux to be in, is [AgentPhoneStatus.DESKTOP_ONLY]: it can't be installed.
         */
        internal fun statusOf(
            spec: ExternalAgentSpec,
            linuxReady: Boolean,
            running: Boolean,
            installed: Set<String>?,
            signedIn: Boolean?,
            outcome: AgentPhoneStatus?,
            checking: Boolean = false,
        ): AgentPhoneStatus = when {
            !spec.runsOnPhone -> AgentPhoneStatus.DESKTOP_ONLY
            !linuxReady -> if (spec.phoneWithdrawn) AgentPhoneStatus.DESKTOP_ONLY else AgentPhoneStatus.LINUX_MISSING
            running -> AgentPhoneStatus.RUNNING
            installed == null -> AgentPhoneStatus.CHECKING
            spec.binary !in installed -> if (spec.phoneWithdrawn) AgentPhoneStatus.DESKTOP_ONLY else AgentPhoneStatus.NOT_INSTALLED
            // Being checked with nothing known yet: not Installed, which would then jump to Ready or Needs sign-in.
            checking && signedIn == null && outcome == null -> AgentPhoneStatus.CHECKING_SIGN_IN
            else -> known(spec, signedIn, outcome)
        }

        /** An installed agent from its sign-in check and what its last chat saw. */
        private fun known(spec: ExternalAgentSpec, signedIn: Boolean?, outcome: AgentPhoneStatus?): AgentPhoneStatus = when {
            // No sign-in file is the surest sign; a chat that was told "sign in" comes next.
            signedIn == false -> notSignedIn(spec, outcome)
            // One that needs no sign-in is Ready (signed in) only when its check says so: a chat that opened says nothing about it.
            spec.signInOptional && signedIn != true && outcome == AgentPhoneStatus.READY -> AgentPhoneStatus.READY_NO_SIGN_IN
            else -> outcome ?: if (signedIn == true) AgentPhoneStatus.READY else AgentPhoneStatus.INSTALLED
        }

        /** An installed agent Locus's check found not signed in: one that needs no sign-in is ready, unless a chat really asked for one. */
        private fun notSignedIn(spec: ExternalAgentSpec, outcome: AgentPhoneStatus?): AgentPhoneStatus = when {
            !spec.signInOptional || outcome == AgentPhoneStatus.NEEDS_SIGN_IN -> AgentPhoneStatus.NEEDS_SIGN_IN
            else -> AgentPhoneStatus.READY_NO_SIGN_IN
        }
    }
}

/** Where the chat's agent runs, a machine by its name among [hosts]. */
private fun dev.locus.core.database.ExternalAgentChatEntity.where(hosts: List<dev.locus.core.model.SshHost>): ExternalWhere =
    hostId?.let { id -> ExternalWhere.Ssh(id, hosts.firstOrNull { it.id == id }?.alias.orEmpty(), cwd) } ?: ExternalWhere.Phone(cwd.removePrefix(ProjectFiles.GUEST_ROOT).trim('/'))

/** The user wrote to the agent, or a message is queued or being sent. */
private val ExternalChatState.sentSomething: Boolean get() = queued != null || working || transcript.items.any { it is ExternalItem.User }
