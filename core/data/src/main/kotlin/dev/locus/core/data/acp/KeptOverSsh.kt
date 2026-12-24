package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.ssh.SshService
import dev.locus.core.model.SshHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshSession
import java.util.UUID
import kotlin.time.Duration

/**
 * Starts agents on SSH machines so that they outlive the connection, and attaches to them again
 * (docs/design/external-agents.md, "Keeping the turn alive"), for [AgentLauncher].
 */
internal class KeptOverSsh(
    private val ssh: SshService,
    private val store: KeptStore,
    private val switches: StateFlow<Long>,
    /** Outlives the chats: runs are stopped in it. */
    private val scope: CoroutineScope,
    /** The user's limit; null: Off. */
    private val limit: suspend () -> Duration?,
    private val timings: KeptTimings = KeptTimings(),
    private val limits: (Duration) -> KeptLimits = { KeptLimits(it) },
) {
    /** An agent to start: [command] for chat [chatId] on [where], going on for [away] without the phone. */
    class Start(val chatId: String, val command: String, val where: ExternalWhere.Ssh, val away: Duration)

    /** The start of chat [chatId]'s agent when it's to be kept; null: the setting is Off. */
    suspend fun wanted(chatId: String, command: String, where: ExternalWhere.Ssh): Start? =
        limit()?.takeIf { KeptScripts.valid(chatId) }?.let { Start(chatId, command, where, it) }

    /**
     * Starts [what] over [link] and serves [ready]'s transport until this connection ends; null when the
     * machine can't keep an agent (then nothing runs there). The transport is to go on without it ([KeptTransport.keepUp]).
     */
    suspend fun start(what: Start, link: SshLink, ready: CompletableDeferred<AcpTransport>): KeptTransport? {
        val (client, host) = link.client to link.host
        val chatId = what.chatId
        val where = what.where
        val run = UUID.randomUUID().toString().take(RUN_CHARS)
        val script = KeptScripts.start(chatId, run, AgentLauncher.agentCommand(what.command, where.cwd), limits(what.away))
        val said = try {
            ssh.execOn(client, host, script, START_TIMEOUT_MS)
        } catch (_: ToolException) {
            // No second channel beside the agent's: this machine can't.
            KeptScripts.SAYS
        }
        if (KeptScripts.STILL_THERE in said) throw ToolException("Couldn't stop the agent left running on ${where.hostLabel}.")
        // No answer in time: it may have started all the same, and there must not be two.
        val unsure = KeptScripts.SAYS !in said && !said.startsWith("Exit code ")
        if (unsure && !stopOver(client, host, chatId, run)) throw ToolException("${where.hostLabel} didn't answer in time.")
        if (KeptScripts.STARTED !in said) return null
        val machine = Machine(chatId, run, where)
        val transport = transport(machine, KeptRun(run), what.away)
        ready.complete(transport)
        transport.serve(machine.channel(link, 0))
        return transport
    }

    /** Goes on with [run], which an earlier start left on [where]: the transport attaches by itself, in [scope]. */
    suspend fun attach(chatId: String, run: KeptRun, where: ExternalWhere.Ssh, scope: CoroutineScope): AcpTransport? {
        if (!KeptScripts.valid(chatId) || !KeptScripts.valid(run.run)) return null
        val transport = transport(Machine(chatId, run.run, where), run, limit() ?: timings.limit)
        scope.launch { transport.keepUp() }
        return transport
    }

    /** Stops the runs that couldn't be stopped before, over [client]. */
    suspend fun stopOrphans(client: SshClient, host: SshHost) {
        for (orphan in store.orphans(host.id)) if (stopOver(client, host, orphan.chatId, orphan.run)) store.dropOrphan(orphan)
    }

    /**
     * Stops [run] of [chatId] over a connection of its own, without waiting for it: noted first, so it's stopped at the
     * next contact with the machine ([stopOrphans]) when it can't be reached now. A start of the chat meanwhile stops
     * the run itself before anything else.
     */
    suspend fun stop(chatId: String, run: String, where: ExternalWhere.Ssh) {
        if (!KeptScripts.valid(chatId) || !KeptScripts.valid(run)) return
        store.addOrphan(KeptStore.Orphan(where.hostId, chatId, run))
        // runCatching: a machine that can't be reached or refuses leaves the note.
        scope.launch { runCatching { ssh.withOpenClient(where.hostId, ::stopOrphans) } }
    }

    /** Whether nothing of [chatId]'s agent runs on [client]'s machine any more; stops what does. Every run of it, noted or not. */
    suspend fun stopAll(client: SshClient, host: SshHost, chatId: String): Boolean {
        if (!KeptScripts.valid(chatId)) return true
        val gone = KeptScripts.STOPPED in ssh.execOn(client, host, KeptScripts.stopAll(chatId), STOP_TIMEOUT_MS)
        if (gone) store.orphans(host.id).filter { it.chatId == chatId }.forEach { store.dropOrphan(it) }
        return gone
    }

    private fun transport(machine: Machine, run: KeptRun, away: Duration) =
        KeptTransport(machine, run, timings.copy(limit = away), switches, orphaned = { stop(machine.chatId, run.run, machine.where) })

    /** Whether nothing of [run] runs any more: stopped, or its folder (and with it the script) is gone. */
    private suspend fun stopOver(client: SshClient, host: SshHost, chatId: String, run: String): Boolean {
        val said = ssh.execOn(client, host, KeptScripts.stop(chatId, run), STOP_TIMEOUT_MS)
        return KeptScripts.STOPPED in said || (KeptScripts.STILL_THERE !in said && said.startsWith("Exit code "))
    }

    private inner class Machine(val chatId: String, private val run: String, val where: ExternalWhere.Ssh) : KeptMachine {
        override suspend fun attach(from: Long, use: suspend (KeptChannel) -> Unit) = ssh.withClient(where.hostId) { client, host ->
            use(channel(SshLink(client, host, client.openSession() ?: throw ToolException("Couldn't open a session on ${host.alias}.")), from))
        }

        suspend fun channel(link: SshLink, from: Long): KeptChannel {
            if (!link.session.requestExec(KeptScripts.attach(chatId, run, from))) throw ToolException("${link.host.alias} refused to run the agent.")
            return Channel(link.client, link.session) { stopOver(link.client, link.host, chatId, run) }
        }
    }

    private class Channel(private val client: SshClient, private val session: SshSession, private val stop: suspend () -> Boolean) : KeptChannel {
        override val stdout get() = session.stdout
        override val stderr get() = session.stderr
        override suspend fun write(bytes: ByteArray) = session.write(bytes)
        override suspend fun alive(): Boolean = client.answers()
        override suspend fun exited(): Boolean = withTimeoutOrNull(EXIT_MS) { session.exitInfo.await() } != null && client.answers()
        override suspend fun stopRun(): Boolean = stop()
    }

    private companion object {
        const val RUN_CHARS = 13
        const val START_TIMEOUT_MS = 30_000L
        const val STOP_TIMEOUT_MS = 20_000L
        const val EXIT_MS = 1_500L
    }
}
