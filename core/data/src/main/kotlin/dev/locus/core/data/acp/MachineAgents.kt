package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.agent.ExternalRuns
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.remote.SshRefusedException
import dev.locus.core.remote.SshService
import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.ProjectRemote
import dev.locus.core.model.SshHost
import dev.locus.core.model.ToolPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SshClient
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/** One agent on one SSH machine. */
data class MachineAgent(val agentId: String, val hostId: String)

/** What holds for a chat in one project on the user's machines. */
data class MachineRules(
    /** Locus may run commands of its own there: a check, an install, a sign-in ([MachineAgents.allowed]). */
    val commands: Boolean = true,
    /** The machine and folder the project is linked to. */
    val link: ProjectRemote? = null,
)

/** How an agent stood on a machine when Locus last looked (docs/design/external-agents.md, "An agent's state on a machine"). */
data class MachineAgentState(
    /** Null: never looked. */
    val status: Status? = null,
    val checking: Boolean = false,
    val checkedAt: Long = 0,
    /** Why it couldn't be reached, in the connection's own words. */
    val message: String = "",
    /** The version it said it is, when it was asked ([ExternalAgentSpec.oldest]) or a chat there heard it. */
    val version: String? = null,
) {
    /** Whether it's signed in there; null when that isn't known. */
    val signedIn: Boolean?
        get() = when (status) {
            Status.READY -> true
            Status.NEEDS_SIGN_IN, Status.READY_NO_SIGN_IN -> false
            else -> null
        }

    enum class Status {
        READY,

        /** There, not signed in, and it works without ([ExternalAgentSpec.signInOptional]). */
        READY_NO_SIGN_IN,

        /** There; whether it's signed in can't be told. */
        INSTALLED,
        NEEDS_SIGN_IN,
        NOT_INSTALLED,

        /** The machine answered, but not whether the agent is there (a custom command Locus can't look up). */
        UNKNOWN,
        UNREACHABLE,

        /** The machine or its host key refused; trying again alone won't help. */
        REFUSED,
    }
}

/**
 * Coding agents on the user's SSH machines: whether each is there and signed in, looked up only when asked, and setting
 * one up with its documented command. All of it is commands on the machine, so none runs where the user set ssh_exec to
 * Deny ([allowed]).
 */
@Singleton
class MachineAgents @Inject constructor(
    private val ssh: SshService,
    private val settings: SettingsRepository,
    private val runs: ExternalRuns,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    /** The agent by its id; tests put a harmless one there. */
    internal var find: (id: String, custom: List<CustomAgent>) -> ExternalAgentSpec? = AgentCatalog::find

    /** How long stopping a sign-in waits to hear which program it is. Tests shorten it. */
    internal var announceMs = MachineProgram.ANNOUNCE_TIMEOUT_MS

    private val _states = MutableStateFlow<Map<MachineAgent, MachineAgentState>>(emptyMap())
    val states: StateFlow<Map<MachineAgent, MachineAgentState>> = _states.asStateFlow()

    private val _install = MutableStateFlow<AgentInstall?>(null)

    /** The install running on a machine, or the one that just ended there. */
    val install: StateFlow<AgentInstall?> = _install.asStateFlow()
    private var installJob: Job? = null

    /** [MachineRules] for [projectId]'s chats, as they are and change. */
    fun rules(projectId: String?): Flow<MachineRules> =
        settings.settings.map { s -> MachineRules(allowed(s, projectId), projectId?.let { s.projectRemotes[it] }) }.distinctUntilChanged()

    /** Looks at [agentId] on [hostId], unless that was done in the last ten minutes ([force]: again anyway) or commands there are denied. Returns the look, null when none starts. */
    fun check(agentId: String, hostId: String, projectId: String? = null, force: Boolean = false): Job? {
        val key = MachineAgent(agentId, hostId)
        val last = _states.value[key]
        val fresh = last?.status in SETTLED && System.currentTimeMillis() - (last?.checkedAt ?: 0) < FRESH_MS
        if (last?.checking == true || (fresh && !force)) return null
        return scope.launch {
            val s = settings.current()
            val spec = find(agentId, s.customAgents)
            if (spec == null || !allowed(s, projectId)) return@launch
            _states.update { it + (key to (it[key] ?: MachineAgentState()).copy(checking = true)) }
            var found: MachineAgentState? = null
            try {
                found = reached { withTimeoutOrNull(CHECK_TIMEOUT_MS) { ssh.withClient(hostId) { client, host -> look(client, host, spec) } } ?: done(MachineAgentState.Status.UNREACHABLE) }
            } finally {
                _states.update { it + (key to (found ?: it[key]?.copy(checking = false) ?: MachineAgentState())) }
            }
        }
    }

    private suspend fun look(client: SshClient, host: SshHost, spec: ExternalAgentSpec): MachineAgentState {
        // A custom agent's command may start with anything ("FOO=1 agent"): only a plain name or path is looked up.
        if (!PROGRAM.matches(spec.binary)) return done(MachineAgentState.Status.UNKNOWN)
        val check = "command -v ${spec.binary} || exit $MISSING\n( ${spec.machineCheck ?: "exit 2"}\n)"
        // Its version only where one matters. Asked with the check: another command would cost another round trip.
        val (code, said) = if (spec.oldest == null) {
            MachineShell.exitCode(ssh, client, host, check, CHECK_TIMEOUT_MS) to ""
        } else {
            MachineShell.exitCodeAnd(ssh, client, host, check, AgentVersion.guarded(spec), CHECK_TIMEOUT_MS)
        }
        return done(
            when (code) {
                0 -> MachineAgentState.Status.READY
                1 -> if (spec.signInOptional) MachineAgentState.Status.READY_NO_SIGN_IN else MachineAgentState.Status.NEEDS_SIGN_IN
                MISSING -> MachineAgentState.Status.NOT_INSTALLED
                null -> MachineAgentState.Status.UNKNOWN
                else -> MachineAgentState.Status.INSTALLED
            },
        ).copy(version = AgentVersion.of(said))
    }

    /** [block]'s state, or why the machine couldn't be asked. */
    private suspend fun reached(block: suspend () -> MachineAgentState): MachineAgentState = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: SshRefusedException) {
        done(MachineAgentState.Status.REFUSED, e.message.orEmpty())
    } catch (e: ToolException) {
        done(MachineAgentState.Status.UNREACHABLE, e.message.orEmpty())
    } catch (e: java.io.IOException) {
        done(MachineAgentState.Status.UNREACHABLE, e.message.orEmpty())
    }

    /** What a chat with [spec] on [hostId] just learned: it opened, isn't there, or asked to sign in. The version stays as last [heard]. */
    internal fun saw(spec: ExternalAgentSpec, hostId: String, phase: ExternalPhase) {
        val key = MachineAgent(spec.id, hostId)
        val problem = (phase as? ExternalPhase.Offline)?.problem
        _states.update { all ->
            val before = all[key]
            val status = when {
                // One that works without a sign-in opened: that says nothing about the sign-in.
                phase is ExternalPhase.Ready -> if (spec.signInOptional) optionalReady(before?.status) else MachineAgentState.Status.READY
                phase is ExternalPhase.SignIn -> MachineAgentState.Status.NEEDS_SIGN_IN
                problem is ExternalProblem.NotInstalled -> MachineAgentState.Status.NOT_INSTALLED
                else -> null
            }
            if (status == null) return
            val base = before?.takeIf { it.status == status } ?: done(status)
            all + (key to base.copy(version = before?.version.takeIf { status != MachineAgentState.Status.NOT_INSTALLED }))
        }
    }

    /** The [version] an agent on [hostId] just said it is. */
    internal fun heard(agentId: String, hostId: String, version: String) {
        val key = MachineAgent(agentId, hostId)
        _states.update { it + (key to (it[key] ?: MachineAgentState()).copy(version = version)) }
    }

    /** Runs [agentId]'s documented install command on [hostId]. Only for a command the user has just been shown and confirmed. */
    fun install(agentId: String, hostId: String, projectId: String? = null) {
        val spec = find(agentId, emptyList())?.takeIf { it.desktopInstall.isNotBlank() }
        if (_install.value?.running == true || spec == null) return
        _install.value = AgentInstall(agentId, 1, 1, "", hostId = hostId)
        val busyKey = "install:$agentId@$hostId"
        installJob = scope.launch {
            // Kept alive by the foreground service, as an install on the phone is.
            runs.busy(busyKey, true)
            var end = InstallEnd(AgentInstall.Result.FAILED, null)
            try {
                end = runInstall(spec, hostId, projectId)
            } catch (e: CancellationException) {
                end = InstallEnd(AgentInstall.Result.CANCELLED, null)
                throw e
            } finally {
                runs.busy(busyKey, false)
                end.state?.let { state -> _states.update { it + (MachineAgent(agentId, hostId) to state) } }
                // Last: once the end shows, Try again may start the next one.
                _install.update { it?.copy(result = end.result, signedIn = end.state?.signedIn) }
            }
        }
    }

    private class InstallEnd(val result: AgentInstall.Result, val state: MachineAgentState?)

    private suspend fun runInstall(spec: ExternalAgentSpec, hostId: String, projectId: String?): InstallEnd {
        var ended: AgentInstall.Result? = null
        val state = reached {
            if (!allowed(settings.current(), projectId)) throw SshRefusedException("Commands on SSH machines are set to Deny.")
            ssh.withOpenClient(hostId) { client, host ->
                val code = InstallRun(ssh, _install).run(client, host, spec.desktopInstall)
                _install.update { it?.copy(exitCode = code) }
                // Ended well and still not there: the installer's own words say why, so that's a failure too.
                look(client, host, spec).also { ended = if (code == 0 && it.status != MachineAgentState.Status.NOT_INSTALLED) AgentInstall.Result.DONE else AgentInstall.Result.FAILED }
            }
        }
        if (ended == null) _install.update { it?.copy(log = (it.log + "\n" + state.message).trim()) }
        return InstallEnd(ended ?: AgentInstall.Result.FAILED, state)
    }

    fun cancelInstall() {
        installJob?.cancel()
    }

    fun dismissInstall() {
        if (_install.value?.running != true) _install.value = null
    }

    /** [hostId] for a sign-in to run on ([AgentSignIns.start]). */
    internal fun login(hostId: String, projectId: String?) = LoginMachine(hostId) { tty, block ->
        if (!allowed(settings.current(), projectId)) throw SshRefusedException("Commands on SSH machines are set to Deny.")
        ssh.withOpenClient(hostId) { client, host -> block(MachineLogin(ssh, client, host, tty, announceMs)) }
    }

    companion object {
        /** Whether Locus may run commands of its own on SSH machines, in [projectId]'s chats or outside projects. */
        fun allowed(s: AppSettings, projectId: String?): Boolean =
            ProjectRepository.policyFor("ssh_exec", ToolPolicy.ASK, s, projectId) != ToolPolicy.DENY

        private fun done(status: MachineAgentState.Status, message: String = "") =
            MachineAgentState(status, checkedAt = System.currentTimeMillis(), message = message)

        private fun optionalReady(before: MachineAgentState.Status?) =
            before.takeIf { it == MachineAgentState.Status.READY || it == MachineAgentState.Status.READY_NO_SIGN_IN } ?: MachineAgentState.Status.INSTALLED

        private const val CHECK_TIMEOUT_MS = 30_000L
        private const val FRESH_MS = 10 * 60_000L

        /** What the check exits with when the program isn't there: no agent's own check uses it. */
        private const val MISSING = 97

        /** A program's name or path that needs no quoting (`~` is left to the shell). */
        private val PROGRAM = Regex("[A-Za-z0-9._+~/-]+")

        /** Answers that hold for a while; a machine that couldn't be reached is asked again each time. */
        private val SETTLED = MachineAgentState.Status.entries.toSet() -
            setOf(MachineAgentState.Status.UNREACHABLE, MachineAgentState.Status.REFUSED, MachineAgentState.Status.UNKNOWN)
    }
}

/** An installer running on a machine, its output shown in [install] as it comes. */
private class InstallRun(private val ssh: SshService, private val install: MutableStateFlow<AgentInstall?>) {
    /** Runs [command] as it is, with nothing to read and no terminal, its output live in [install]; its exit code. */
    suspend fun run(client: SshClient, host: SshHost, command: String): Int {
        val program = MachineProgram.open(ssh, client, host)
        var over = false
        return try {
            program.begin("exec 2>&1 </dev/null\n$command", tty = false)
            follow(program.output)
            // The output ended; the exit code follows it.
            val code = withTimeoutOrNull(EXIT_WAIT_MS) {
                var c = program.exitCode()
                while (c == null) {
                    delay(EXIT_POLL_MS)
                    c = program.exitCode()
                }
                c
            }
            over = code != null
            code ?: throw ToolException("${host.alias} didn't say how the install ended.")
        } finally {
            withContext(NonCancellable) {
                val gone = program.stop()
                if (!over && !gone) install.update { it?.copy(mayStillRun = true) }
            }
        }
    }

    private suspend fun follow(output: InputStream) {
        val log = InstallLog()
        val reader = output.reader(Charsets.UTF_8)
        val chunk = CharArray(BUFFER)
        while (true) {
            val n = runInterruptible(Dispatchers.IO) { reader.read(chunk) }
            if (n < 0) break
            log.feed(0, String(chunk, 0, n))
            install.update { it?.copy(log = log.text()) }
        }
        log.close()
        install.update { it?.copy(log = log.text()) }
    }

    private companion object {
        const val EXIT_WAIT_MS = 10_000L
        const val EXIT_POLL_MS = 50L
        const val BUFFER = 4_096
    }
}

/** [LoginLauncher] on an open connection to a machine; [tty]: the login gets a terminal. */
private class MachineLogin(
    private val ssh: SshService,
    private val client: SshClient,
    private val host: SshHost,
    private val tty: Boolean,
    private val announceMs: Long,
) : LoginLauncher {
    @Volatile override var mayStillRun = false
        private set

    // [env] is in the command already ([AgentLogin.machineCommand]).
    override suspend fun start(command: String, env: Map<String, String>): LoginProcess {
        val program = MachineProgram.open(ssh, client, host, announceMs)
        var begun = false
        try {
            program.begin(if (tty) command else "exec 2>&1\n$command", tty)
            begun = true
        } finally {
            // Nobody has it to stop yet, and the machine may have started it before the Cancel.
            if (!begun) withContext(NonCancellable) { end(program) }
        }
        return object : LoginProcess {
            override val output: InputStream = program.output
            override fun write(text: String) = kotlinx.coroutines.runBlocking { program.write(text) }
            override fun exitCode(): Int? = program.exitCode()
            override suspend fun stop() = end(program)
        }
    }

    private suspend fun end(program: MachineProgram) {
        if (!program.stop()) mayStillRun = true
    }

    override suspend fun run(command: String, timeoutMs: Long): Int? = MachineShell.exitCode(ssh, client, host, command, timeoutMs)
}
