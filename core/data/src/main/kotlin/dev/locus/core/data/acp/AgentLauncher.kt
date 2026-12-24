package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.mcp.LocalLaunch
import dev.locus.core.data.mcp.StdioProcess
import dev.locus.core.data.ssh.SshService
import dev.locus.core.linux.LinuxEnvironment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.connectbot.sshlib.PingResult
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SshClient
import java.io.InputStream
import java.io.OutputStream

/**
 * Starts agents where the chat says: in Locus's Linux ([ExternalWhere.Phone]) or over SSH
 * ([ExternalWhere.Ssh]). The environment is the minimum either way: Linux's own variables on the phone
 * (no vault secret is ever added), the login shell's on the machine.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AgentLauncher internal constructor(
    private val linux: LinuxEnvironment,
    private val ssh: SshService,
    /** Keeps agents on SSH machines working when the connection drops; null: never (tests of the plain channel). */
    private val keeper: KeptOverSsh? = null,
) : ExternalLauncher {
    override suspend fun launch(command: String, where: ExternalWhere, scope: CoroutineScope): AcpTransport = when (where) {
        is ExternalWhere.Phone -> phone(command, where, scope)
        is ExternalWhere.Ssh -> machine(command, where, scope, null)
    }

    override suspend fun launchFor(chatId: String, command: String, where: ExternalWhere, scope: CoroutineScope): AcpTransport {
        val keep = (where as? ExternalWhere.Ssh)?.let { keeper?.wanted(chatId, command, it) }
        return if (keep != null) machine(command, keep.where, scope, keep) else launch(command, where, scope)
    }

    override suspend fun attach(chatId: String, run: KeptRun, where: ExternalWhere, scope: CoroutineScope): AcpTransport? =
        (where as? ExternalWhere.Ssh)?.let { keeper?.attach(chatId, run, it, scope) }

    override suspend fun stopKept(chatId: String, run: KeptRun, where: ExternalWhere) {
        if (where is ExternalWhere.Ssh) keeper?.stop(chatId, run.run, where)
    }

    private suspend fun phone(command: String, where: ExternalWhere.Phone, scope: CoroutineScope): AcpTransport {
        // No extra variables: Linux's own (HOME, PATH, LANG …) and nothing from the vault.
        val process = linux.startPiped(command, emptyMap(), where.cwd)
        return StreamTransport(
            object : StdioProcess {
                override val stdin: OutputStream = process.outputStream
                override val stdout: InputStream = process.inputStream
                override val stderr: InputStream = process.errorStream
                override val isAlive: Boolean get() = runCatching { process.exitValue(); false }.getOrDefault(true)
                override val exitCode: Int? get() = runCatching { process.exitValue() }.getOrNull()
                override suspend fun stop() = linux.stopPiped(process)
            },
            scope,
        )
    }

    /**
     * The agent on the machine, through the user's login shell so the PATH their terminal has (nvm, Homebrew) is there.
     * With [keep] it runs so that it outlives the connection
     * ([KeptOverSsh]); where the machine can't do that, and without [keep], it is an exec channel of one SSH connection
     * for the agent's life.
     */
    private suspend fun machine(command: String, where: ExternalWhere.Ssh, scope: CoroutineScope, keep: KeptOverSsh.Start?): AcpTransport {
        val ready = CompletableDeferred<AcpTransport>()
        val job = scope.launch {
            // runCatching: whatever fails the connection (SSH, auth, the exec) is the launch's failure, or the connection's end.
            var kept: KeptTransport? = null
            runCatching {
                ssh.withClient(where.hostId) { client, host ->
                    // The agent's channel first: sshlib ends the connection when its last channel closes, as one that ran a
                    // short command does. And a server that allows one channel at a time still runs the agent on it.
                    val session = client.openSession() ?: throw ToolException("Couldn't open a session on ${host.alias}.")
                    if (keeper != null) runCatching { keeper.stopOrphans(client, host) }
                    if (keep != null) kept = keeper?.start(keep, SshLink(client, host, session), ready)
                    if (kept == null && !ready.isCompleted) serve(SshLink(client, host, session), agentCommand(command, where.cwd), scope, ready)
                }
            }.onFailure { ready.completeExceptionally(it) }
            // The connection is over; the agent isn't while a turn runs.
            if (ready.isCompleted && !ready.isCancelled) (kept ?: ready.await().takeIf { it.kept != null } as KeptTransport?)?.keepUp()
        }
        return runCatching { ready.await() }.onFailure { job.cancel() }.getOrThrow()
    }

    /** Runs [remote] (the agent, see [remoteCommand]) on [link] and hands its transport to [ready]; returns once the agent or the connection ends. */
    private suspend fun serve(link: SshLink, remote: String, scope: CoroutineScope, ready: CompletableDeferred<AcpTransport>) {
        val client = link.client
        val session = link.session
        val done = CompletableDeferred<Unit>()
        if (!session.requestExec(remote)) {
            session.close()
            throw ToolException("${link.host.alias} refused to run the agent.")
        }
        val dropped = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val watcher = scope.launch {
            val cause = client.disconnectedFlow.first()
            dropped.set(cause?.message ?: "connection lost")
            done.complete(Unit)
        }
        val transport = ChannelTransport(
            stdout = session.stdout,
            stderr = session.stderr,
            write = { bytes -> session.write(bytes) },
            stop = {
                runCatching { session.sendEof() }
                runCatching { session.close() }
                done.complete(Unit)
            },
            exit = {
                dropped.get()?.let { AcpEnd.Disconnected(it) } ?: if (session.exitInfo.isCompleted) {
                    when (val e = runCatching { session.exitInfo.getCompleted() }.getOrNull()) {
                        is SessionExit.Status -> AcpEnd.Exited(e.code.toInt())
                        is SessionExit.Signal -> AcpEnd.Signalled(e.signalName)
                        null -> AcpEnd.Disconnected(null)
                    }
                } else if (!session.isOpen) {
                    AcpEnd.Disconnected(null)
                } else {
                    null
                }
            },
            scope = scope,
            ping = { client.answers() },
            // The connection stopped answering: let it go now ([AcpTransport.drop]); withClient disconnects it.
            cut = { done.complete(Unit) },
        )
        ready.complete(transport)
        // Keep the connection open until the agent ends, Locus stops it, or the connection drops.
        select {
            done.onAwait { }
            session.exitInfo.onAwait { }
        }
        watcher.cancel()
    }

    /**
     * Stops [program], the agent a dropped connection left running on the machine, over a connection of its own (the
     * machine, its host key and credentials checked again): only while its pid still runs and started when it said
     * ([RemoteAgentScripts.stop]). Throws as [SshService.withClient] does when the machine can't be reached or refuses.
     */
    override suspend fun stopLeft(program: RemoteProgram, where: ExternalWhere.Ssh) {
        if (!program.valid) return
        val gone = ssh.withClient(where.hostId) { client, host -> gone(client, host, program) }
        if (!gone) throw ToolException("Couldn't stop the agent left running on ${where.hostLabel}.")
    }

    private suspend fun gone(client: SshClient, host: dev.locus.core.model.SshHost, program: RemoteProgram): Boolean {
        val out = ssh.execOn(client, host, RemoteAgentScripts.stop(program), STOP_TIMEOUT_MS)
        return RemoteAgentScripts.STOPPED in out || RemoteAgentScripts.GONE in out
    }

    override suspend fun stopAll(chatId: String, program: RemoteProgram?, where: ExternalWhere.Ssh): Boolean = ssh.withOpenClient(where.hostId) { client, host ->
        val kept = keeper?.stopAll(client, host, chatId) ?: true
        kept && (program?.takeIf { it.valid }?.let { gone(client, host, it) } ?: true)
    }

    companion object {
        /** How long stopping a program left behind may take: its own 3 s, and the round trips around it. */
        private const val STOP_TIMEOUT_MS = 20_000L

        /**
         * [remoteCommand] for the agent itself: before it starts, the line that says which process runs it
         * ([RemoteAgentScripts.ANNOUNCE], read by [ChannelTransport] into [AcpTransport.program]).
         */
        fun agentCommand(command: String, cwd: String): String = remoteCommand("sh -c ${LocalLaunch.shellQuote(RemoteAgentScripts.ANNOUNCE)} && $command", cwd)

        /**
         * The command line the machine runs: the user's login shell (so their PATH is set up), `cd` into
         * the chat's folder, then the agent, also found where the vendors' installers put it ([MachineShell.AGENT_PATH]).
         * Every part is quoted for the outer `sh`.
         */
        fun remoteCommand(command: String, cwd: String): String {
            val inner = "cd -- ${LocalLaunch.shellQuote(cwd)} && ${MachineShell.AGENT_PATH} && $command"
            return "exec \"\${SHELL:-/bin/sh}\" -lc ${LocalLaunch.shellQuote(inner)}"
        }
    }
}

/** A connection to [host] with the channel the agent (or what it's attached through) is to run on, open but nothing on it yet. */
internal class SshLink(val client: SshClient, val host: dev.locus.core.model.SshHost, val session: org.connectbot.sshlib.SshSession)

/** A round trip to the machine: SSH's ping (OpenSSH 9.5+), else a session channel opened and closed, which any server answers. */
internal suspend fun SshClient.answers(): Boolean = when (ping()) {
    is PingResult.Success -> true
    PingResult.NotSupported -> openSession()?.also { runCatching { it.close() } } != null
    else -> false
}

/**
 * Whether the agent's sign-in [check] passes on the machine [where] runs it, in its folder through the login shell: true,
 * false, or null when it can't tell (asked only after the agent stopped answering, to tell a missing sign-in from a
 * broken agent).
 */
internal suspend fun SshService.signedIn(where: ExternalWhere.Ssh, check: String): Boolean? = runCatching {
    val out = exec(where.hostId, AgentLauncher.remoteCommand("($check); echo \"$CHECK_MARK\$?\"", where.cwd), timeoutMs = CHECK_TIMEOUT_MS, maxChars = CHECK_CHARS)
    when (out.substringAfterLast(CHECK_MARK, "").trim().substringBefore('\n').trim()) {
        "0" -> true
        "1" -> false
        else -> null
    }
}.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else null }

/** Marks the credential check's exit status in an SSH command's output. */
private const val CHECK_MARK = "@@locus-signed-in "
private const val CHECK_TIMEOUT_MS = 15_000L
private const val CHECK_CHARS = 2_000

/**
 * Runs an agent's terminal commands in Locus's Linux (terminal/create): `/bin/sh -c` in the folder the
 * agent asked for, with only the variables it named added to Linux's own; stdout and stderr read together.
 */
class LinuxTerminalStarter(private val linux: LinuxEnvironment) : TerminalStarter {
    override suspend fun start(commandLine: String, cwd: String, env: Map<String, String>): TerminalProcess {
        val process = linux.startPiped(commandLine, env, cwd)
        runCatching { process.outputStream.close() }
        return object : TerminalProcess {
            override suspend fun pump(onText: (String) -> Unit) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                kotlinx.coroutines.coroutineScope {
                    listOf(process.inputStream, process.errorStream).forEach { stream ->
                        launch {
                            stream.reader(Charsets.UTF_8).use { reader ->
                                val chunk = CharArray(BUFFER)
                                while (true) {
                                    val n = runCatching { reader.read(chunk) }.getOrDefault(-1)
                                    if (n < 0) break
                                    onText(String(chunk, 0, n))
                                }
                            }
                        }
                    }
                }
            }

            override suspend fun awaitExit(): Int = kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) { process.waitFor() }

            override suspend fun kill() = linux.stopPiped(process, graceMs = KILL_GRACE_MS)
        }
    }

    private companion object {
        const val BUFFER = 4_096
        const val KILL_GRACE_MS = 300L
    }
}
