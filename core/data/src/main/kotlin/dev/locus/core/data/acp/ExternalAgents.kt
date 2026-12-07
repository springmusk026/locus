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

    /** Its last start asked the user to sign in. */
    NEEDS_SIGN_IN,

    /** Its last start opened a session. */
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
) {
    enum class Result { DONE, FAILED, CANCELLED, LINUX_MISSING }

    val running: Boolean get() = result == null
}

/**
 * External agents (docs/design/external-agents.md): the catalog with the user's custom agents, their
 * state in Locus's Linux, installs, and the chats with them. One [ExternalAgentSession] per open chat.
 */
@Singleton
class ExternalAgents @Inject constructor(
    private val linux: LinuxEnvironment,
    ssh: SshService,
    private val settings: SettingsRepository,
    private val projects: ProjectRepository,
    private val conversations: ConversationDao,
    private val dao: ExternalAgentChatDao,
    workspace: Workspace,
    changes: ChangeRepository,
    private val runs: ExternalRuns,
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
    private val outcomes = MutableStateFlow<Map<String, AgentPhoneStatus>>(emptyMap())
    private val _running = MutableStateFlow<Set<String>>(emptySet())

    /** Each agent's state on the phone, from the last [refresh] and the chats since. */
    val statuses: Flow<Map<String, AgentPhoneStatus>> = combine(agents, installed, outcomes, _running, linux.status) { list, found, outcome, running, linuxStatus ->
        list.associate { a ->
            a.id to when {
                !a.runsOnPhone -> AgentPhoneStatus.DESKTOP_ONLY
                linuxStatus != LinuxStatus.Ready -> AgentPhoneStatus.LINUX_MISSING
                a.id in running -> AgentPhoneStatus.RUNNING
                found == null -> AgentPhoneStatus.CHECKING
                a.binary !in found -> AgentPhoneStatus.NOT_INSTALLED
                else -> outcome[a.id] ?: AgentPhoneStatus.INSTALLED
            }
        }
    }

    private val _install = MutableStateFlow<AgentInstall?>(null)
    val install: StateFlow<AgentInstall?> = _install.asStateFlow()
    private var installJob: Job? = null

    /** Looks again which agents' programs are in Locus's Linux. */
    fun refresh() {
        scope.launch {
            if (!linux.isInstalled) return@launch
            val list = AgentCatalog.builtIn + settings.current().customAgents.map(ExternalAgentSpec::custom)
            val binaries = list.filter { it.runsOnPhone }.map { it.binary }.filter { SAFE_NAME.matches(it) }.distinct()
            val script = binaries.joinToString("; ") { "command -v '$it' >/dev/null 2>&1 && echo '$it'" } + "; true"
            val found = runCatching { linux.run(script, timeoutMs = 30_000, maxChars = 4_000).output }.getOrNull() ?: return@launch
            installed.value = found.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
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
            _install.update { it?.copy(result = result) }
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
        val log = TextTail(6_000)
        try {
            withContext(Dispatchers.IO) {
                runCatching { process.outputStream.close() }
                coroutineScope {
                    val streams = listOf(process.inputStream, process.errorStream).map { stream ->
                        async {
                            stream.bufferedReader().useLines { lines ->
                                lines.forEach { line ->
                                    when {
                                        line.startsWith(ExternalAgentSpec.STEP_MARK) -> {
                                            val n = line.removePrefix(ExternalAgentSpec.STEP_MARK).trim().toIntOrNull() ?: return@forEach
                                            _install.update { it?.copy(step = n.coerceIn(1, total)) }
                                        }
                                        line.startsWith(ExternalAgentSpec.DONE_MARK) -> Unit
                                        else -> {
                                            log.append(line + "\n")
                                            _install.update { it?.copy(log = log.text()) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    streams.forEach { it.await() }
                }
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
            session.state.first { !it.working && it.permissions.isEmpty() && it.queued == null && !it.connecting }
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
        /** A program name Locus puts in a `command -v` line: no quoting surprises. */
        private val SAFE_NAME = Regex("[A-Za-z0-9._+-]+")

        private fun live(phase: ExternalPhase) = phase is ExternalPhase.Ready || phase is ExternalPhase.Working
    }
}
