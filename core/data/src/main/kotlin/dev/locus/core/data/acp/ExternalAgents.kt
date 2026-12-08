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
import dev.locus.core.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

    /** No build for the phone's Linux: only on a desktop over SSH. */
    DESKTOP_ONLY,
    NOT_INSTALLED,
    INSTALLED,

    /** Installed; whether it's signed in is being checked, with no earlier answer. A chat can start. */
    CHECKING_SIGN_IN,

    /** Its sign-in file isn't there, or its last start asked the user to sign in. */
    NEEDS_SIGN_IN,

    /** Signed in (its sign-in file is there), or its last start opened a session. */
    READY,

    /** A chat with it is connected now. */
    RUNNING,
}

/** An external-agent chat in a list: its title, its agent, and where it runs ([hostId] null: the phone). */
data class ExternalChatInfo(
    val id: String,
    val title: String,
    val projectId: String?,
    val agentId: String,
    val hostId: String?,
    val updatedAt: Long,
) {
    companion object {
        internal fun of(row: ExternalAgentChatRow) = ExternalChatInfo(row.conversationId, row.title, row.projectId, row.agentId, row.hostId, row.updatedAt)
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
    workspace: Workspace,
    changes: ChangeRepository,
    private val runs: ExternalRuns,
    /** Signing agents in on the phone, and checking whether they are. */
    val signIns: AgentSignIns,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    private val launcher: ExternalLauncher = AgentLauncher(linux, ssh)
    private val files: ExternalFiles = ProjectFiles(workspace, changes)
    private val sessions = ConcurrentHashMap<String, ExternalAgentSession>()
    private val sessionLock = Mutex()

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
                val found = runCatching { linux.run(script, timeoutMs = 30_000, maxChars = 4_000).output }.getOrNull() ?: return@launch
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
            } finally {
                checking.value = emptySet()
                refreshing.unlock()
            }
            if (again) {
                again = false
                refresh()
            }
        }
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
                if (answer != null) outcomes.update { o -> fresh(o, mapOf(spec.id to answer)) }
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
                signIns.current.value?.takeIf { it.phase == AgentSignIn.Phase.SignedIn }?.let { done -> outcomes.update { it - done.agentId } }
                refresh()
            }
        }
    }

    /** Starts signing [agentId] in on the phone ([AgentSignIns]). */
    fun signIn(agentId: String) {
        scope.launch {
            val spec = AgentCatalog.find(agentId, settings.current().customAgents) ?: return@launch
            signIns.start(spec)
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
        val check = spec.credentialCheck ?: return null
        return when (where) {
            is ExternalWhere.Phone -> signIns.signedIn(spec)
            is ExternalWhere.Ssh -> runCatching {
                val out = ssh.exec(where.hostId, AgentLauncher.remoteCommand("($check); echo \"$CHECK_MARK\$?\"", where.cwd), timeoutMs = CHECK_TIMEOUT_MS, maxChars = CHECK_CHARS)
                when (out.substringAfterLast(CHECK_MARK, "").trim().substringBefore('\n').trim()) {
                    "0" -> true
                    "1" -> false
                    else -> null
                }
            }.getOrElse { if (it is CancellationException) throw it else null }
        }
    }

    /** Installs [agentId] in Locus's Linux with its documented steps ([ExternalAgentSpec.phoneInstall]). */
    fun install(agentId: String) {
        val spec = AgentCatalog.builtIn.firstOrNull { it.id == agentId }
        val script = spec?.installScript()
        if (installJob?.isActive == true || spec == null || script == null) return
        val total = spec.phoneInstall.orEmpty().size
        _install.value = AgentInstall(agentId, 1, total, "")
        installJob = scope.launch {
            // runCatching: any failure of the install (the shell, its streams) is shown as a failed install with its message.
            val result = runCatching { runInstall(agentId, script, total) }.getOrElse { e ->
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
            val signed = if (result == AgentInstall.Result.DONE) signIns.signedIn(spec) else null
            _install.update { it?.copy(result = result, signedIn = signed) }
            refresh()
        }
    }

    fun cancelInstall() {
        installJob?.cancel()
    }

    fun dismissInstall() {
        if (_install.value?.running != true) _install.value = null
    }

    private suspend fun runInstall(agentId: String, script: String, total: Int): AgentInstall.Result {
        val process = linux.startPiped(script, emptyMap())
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
            withContext(Dispatchers.IO) {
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
            }
            val code = withContext(Dispatchers.IO) { process.waitFor() }
            return if (code == 0) AgentInstall.Result.DONE.also { outcomes.update { o -> o - agentId } } else AgentInstall.Result.FAILED
        } finally {
            linux.stopPiped(process)
        }
    }

    /**
     * A new chat with [agentId] in [projectId]'s folder (or the whole workspace), on the phone or, with
     * [hostId], on the machine the project is linked to. Returns its id.
     */
    suspend fun create(agentId: String, projectId: String?, hostId: String?): String {
        val s = settings.current()
        val spec = AgentCatalog.find(agentId, s.customAgents) ?: throw IllegalArgumentException("Unknown agent $agentId")
        val project = projects.get(projectId)
        val cwd = if (hostId == null) {
            ExternalWhere.Phone(project?.folder.orEmpty()).cwd
        } else {
            val remote = projectId?.let { s.projectRemotes[it] }?.takeIf { it.hostId == hostId } ?: throw IllegalArgumentException("The project isn't linked to that machine.")
            remote.folder
        }
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        conversations.upsert(
            ConversationEntity(
                id = id,
                title = spec.name,
                providerId = null,
                systemPrompt = "",
                createdAt = now,
                updatedAt = now,
                hidden = true,
                agentType = Conversation.EXTERNAL_AGENT,
                projectId = project?.id,
            ),
        )
        dao.upsert(ExternalAgentChatEntity(id, agentId, hostId, cwd, null, ExternalTranscript().encode(), now, now))
        return id
    }

    /** The chat's session, made from what's stored the first time it's asked for; null when the chat is gone. */
    suspend fun open(chatId: String): ExternalAgentSession? = sessionLock.withLock {
        // Back in the chat before its agent was stopped: it keeps running.
        leaving.remove(chatId)?.cancel()
        sessions[chatId]?.let { return@withLock it }
        val row = dao.get(chatId) ?: return@withLock null
        val s = settings.current()
        val spec = AgentCatalog.find(row.agentId, s.customAgents) ?: return@withLock null
        val where = row.hostId?.let { hostId ->
            val host = s.sshHosts.firstOrNull { it.id == hostId }
            ExternalWhere.Ssh(hostId, host?.alias ?: hostId, row.cwd)
        } ?: ExternalWhere.Phone(row.cwd.removePrefix(ProjectFiles.GUEST_ROOT).trim('/'))
        val session = ExternalAgentSession(
            chatId = chatId,
            spec = spec,
            where = where,
            initial = ExternalTranscript.decode(row.transcript),
            sessionId = row.acpSessionId,
            launcher = launcher,
            store = Store(),
            files = if (where is ExternalWhere.Phone) files else null,
            parent = scope,
            onBusy = { on -> runs.busy(chatId, on) },
            signedIn = { signedIn(spec, where) },
        )
        sessions[chatId] = session
        if (where is ExternalWhere.Phone) watch(spec.id, session)
        session
    }

    /** The chat screen closed: the agent stops now if it's idle, or when its turn ends. */
    fun left(chatId: String) {
        val session = sessions[chatId] ?: return
        leaving[chatId]?.cancel()
        leaving[chatId] = scope.launch {
            // A message waiting for a sign-in doesn't keep the agent: it starts again after the sign-in.
            session.state.first { !it.working && it.permissions.isEmpty() && (it.queued == null || it.phase is ExternalPhase.SignIn) && !it.connecting }
            session.close()
            leaving.remove(chatId, coroutineContext[Job])
        }
    }

    /** Chats whose screen closed, waiting for their agent to be idle to stop it ([left]). */
    private val leaving = ConcurrentHashMap<String, Job>()

    /** Deletes the chat: stops its agent, then its rows (the transcript goes with the conversation). */
    suspend fun delete(chatId: String) {
        sessions.remove(chatId)?.dispose()
        runs.busy(chatId, false)
        conversations.delete(chatId)
    }

    suspend fun rename(chatId: String, title: String) = conversations.rename(chatId, title)


    /** Notes what a phone chat's agent did (asked to sign in, opened a session, is running) for the Agents screen. */
    private fun watch(agentId: String, session: ExternalAgentSession) {
        scope.launch {
            session.state.collect { s ->
                val phase = s.phase
                val connected = phase is ExternalPhase.Connecting || live(phase)
                val others = sessions.values.any { it !== session && it.spec.id == agentId && live(it.state.value.phase) }
                _running.update { set -> if (connected) set + agentId else if (!others) set - agentId else set }
                when {
                    phase is ExternalPhase.SignIn -> outcomes.update { it + (agentId to AgentPhoneStatus.NEEDS_SIGN_IN) }
                    phase is ExternalPhase.Ready -> outcomes.update { it + (agentId to AgentPhoneStatus.READY) }
                    phase is ExternalPhase.Offline && phase.problem is ExternalProblem.NotInstalled -> installed.update { it?.minus(session.spec.binary) }
                }
            }
        }
    }

    private inner class Store : ExternalChatStore {
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
            val now = System.currentTimeMillis()
            dao.setTranscript(chatId, transcript.encode(), now)
            conversations.touch(chatId, now)
        }

        override suspend fun saveSession(chatId: String, sessionId: String?) = dao.setSession(chatId, sessionId, System.currentTimeMillis())
    }

    companion object {
        /** Marks the credential check's exit status in an SSH command's output. */
        private const val CHECK_MARK = "@@locus-signed-in "
        private const val CHECK_TIMEOUT_MS = 15_000L
        private const val CHECK_CHARS = 2_000
        private const val BUFFER = 4_096
        /** A program name Locus puts in a `command -v` line: no quoting surprises. */
        private val SAFE_NAME = Regex("[A-Za-z0-9._+-]+")

        private fun live(phase: ExternalPhase) = phase is ExternalPhase.Ready || phase is ExternalPhase.Working

        /** [outcomes] without those of agents whose sign-in check just answered (true or false): the check is newer. */
        internal fun fresh(outcomes: Map<String, AgentPhoneStatus>, signed: Map<String, Boolean?>): Map<String, AgentPhoneStatus> =
            outcomes - signed.filterValues { it != null }.keys

        /** An agent's state on the phone from what's known of it ([statuses]). */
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
            !linuxReady -> AgentPhoneStatus.LINUX_MISSING
            running -> AgentPhoneStatus.RUNNING
            installed == null -> AgentPhoneStatus.CHECKING
            spec.binary !in installed -> AgentPhoneStatus.NOT_INSTALLED
            // Being checked with nothing known yet: not Installed, which would then jump to Ready or Needs sign-in.
            checking && signedIn == null && outcome == null -> AgentPhoneStatus.CHECKING_SIGN_IN
            // No sign-in file is the surest sign; a chat that was told "sign in" comes next.
            signedIn == false -> AgentPhoneStatus.NEEDS_SIGN_IN
            else -> outcome ?: if (signedIn == true) AgentPhoneStatus.READY else AgentPhoneStatus.INSTALLED
        }
    }
}
