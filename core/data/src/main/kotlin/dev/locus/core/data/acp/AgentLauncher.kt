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
class AgentLauncher(
    private val linux: LinuxEnvironment,
    private val ssh: SshService,
) : ExternalLauncher {
    override suspend fun launch(command: String, where: ExternalWhere, scope: CoroutineScope): AcpTransport = when (where) {
        is ExternalWhere.Phone -> phone(command, where, scope)
        is ExternalWhere.Ssh -> machine(command, where, scope)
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
     * One SSH connection for the agent's life: an exec channel running the agent in the project's folder,
     * through the user's login shell so the PATH their terminal has (nvm, Homebrew) is there.
     */
    private suspend fun machine(command: String, where: ExternalWhere.Ssh, scope: CoroutineScope): AcpTransport {
        val ready = CompletableDeferred<AcpTransport>()
        val job = scope.launch {
            // runCatching: whatever fails the connection (SSH, auth, the exec) is the launch's failure.
            runCatching { ssh.withClient(where.hostId) { client, host -> serve(client, host.alias, remoteCommand(command, where.cwd), scope, ready) } }
                .onFailure { ready.completeExceptionally(it) }
        }
        return runCatching { ready.await() }.onFailure { job.cancel() }.getOrThrow()
    }

    /** Runs [remote] (the agent, see [remoteCommand]) on [client] and hands its transport to [ready]; returns once the agent or the connection ends. */
    private suspend fun serve(
        client: SshClient,
        alias: String,
        remote: String,
        scope: CoroutineScope,
        ready: CompletableDeferred<AcpTransport>,
    ) {
        val done = CompletableDeferred<Unit>()
        val session = client.openSession() ?: throw ToolException("Couldn't open a session on $alias.")
        if (!session.requestExec(remote)) {
            session.close()
            throw ToolException("$alias refused to run the agent.")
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
        )
        ready.complete(transport)
        // Keep the connection open until the agent ends, Locus stops it, or the connection drops.
        select {
            done.onAwait { }
            session.exitInfo.onAwait { }
        }
        watcher.cancel()
    }

    companion object {
        /**
         * The command line the machine runs: the user's login shell (so their PATH is set up), `cd` into
         * the project's folder, then the agent. Every part is quoted for the outer `sh`.
         */
        fun remoteCommand(command: String, cwd: String): String {
            val inner = "cd -- ${LocalLaunch.shellQuote(cwd)} && $command"
            return "exec \"\${SHELL:-/bin/sh}\" -lc ${LocalLaunch.shellQuote(inner)}"
        }
    }
}
