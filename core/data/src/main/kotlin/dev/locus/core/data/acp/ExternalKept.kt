package dev.locus.core.data.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The kept agent's run of one chat's session ([ExternalAgentSession]; docs/design/external-agents.md, "Keeping the turn
 * alive"): saved with each save of the transcript while a turn runs, and there for the next start to attach to, after
 * Android ended Locus or after Locus stopped trying.
 */
internal class ExternalKept(
    private val chatId: String,
    private val store: ExternalChatStore,
    /** [ExternalTranscript.kept] of the transcript the chat opened with, and the run saved with it. */
    private var number: Long,
    saved: KeptRun?,
) {
    /** The run to attach to at the next start; null when there's none. */
    @Volatile private var waiting: KeptRun? = saved

    /** A turn ran when Android ended Locus and there's no run to attach to. */
    @Volatile private var lost = number != 0L && saved == null

    /** The running connection's, when the agent outlives it. */
    @Volatile var link: KeptLink? = null

    /** Whether the next start has a turn to go on with, or to say it's lost. */
    val pending: Boolean get() = waiting != null || lost

    /** The run to attach to; null when the turn is lost. It stays saved until [take]. */
    val run: KeptRun? get() = waiting

    /** The run is handed over: a connection of its own has it now, or it's given up. */
    fun take(): KeptRun? = waiting.also { waiting = null; lost = false }

    /** Locus stopped trying to reach the machine: [ended]'s run waits for the next start. */
    suspend fun park(ended: KeptLink) {
        val moment = ended.still { }
        waiting = moment.run
        lost = moment.running && moment.run == null
        link = null
    }

    /**
     * Saves the transcript [flushed] gives, with the run it belongs to. The run goes first, under a number of its own;
     * with no turn running the transcript goes first, and the saved run after it.
     */
    suspend fun save(phase: () -> ExternalPhase, flushed: () -> ExternalTranscript) {
        val moment = link?.still(flushed) ?: KeptMoment(flushed(), null, running = false)
        val transcript = moment.value
        val now = moment.run
        // A turn runs that this save can't go with: only the next one can be attached to again.
        val apart = lost || (moment.running && now == null)
        val working = phase() as? ExternalPhase.Working
        val run = now?.copy(since = working?.since ?: now.since, stopping = working?.stopping ?: now.stopping) ?: waiting.takeIf { !moment.running }
        if (run != null) {
            val next = maxOf(number, 0) + 1
            val saved = run.fits && kept(next, run)
            number = if (saved) next else UNSAVED
            store.saveTranscript(chatId, transcript.copy(kept = number))
        } else {
            store.saveTranscript(chatId, transcript.copy(kept = if (apart) UNSAVED else 0))
            if (number != 0L && !apart) kept(0, null)
            if (!apart) number = 0
        }
    }

    private suspend fun kept(next: Long, run: KeptRun?): Boolean = try {
        store.saveKept(chatId, next, run)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    companion object {
        /** [ExternalTranscript.kept] when a turn runs that can't be attached to again (too much on its way, a full disk). */
        const val UNSAVED = -1L
    }
}

/** Saves one chat's transcript, with the run it belongs to ([ExternalKept.save]): at once, or [delayMs] after a change that isn't urgent. */
internal class ExternalSaver(
    private val scope: CoroutineScope,
    private val delayMs: Long,
    private val kept: ExternalKept,
    private val state: StateFlow<ExternalChatState>,
    private val chunks: ExternalChunks,
) {
    private val saving = Mutex()
    private var waiting: Job? = null

    fun soon() {
        if (waiting?.isActive == true) return
        waiting = scope.launch {
            delay(delayMs)
            now()
        }
    }

    /** [block] with no save running or starting meanwhile: it saves the transcript itself. */
    suspend fun <T> alone(block: suspend () -> T): T = saving.withLock { block() }

    /**
     * One save at a time, each reading the state when it runs, so an older transcript never lands last (#533). With the
     * chunks still held: what's saved is everything the agent sent.
     */
    suspend fun now() {
        // runCatching: a save that fails is made again with the next change; the chat goes on.
        saving.withLock { runCatching { kept.save(phase = { state.value.phase }) { chunks.flushed() } } }
    }
}

/** The chat as it goes on with [run], a turn running since before this start: working, the connection being made; [agentId] is its spec's. */
internal fun ExternalChatState.goingOn(run: KeptRun, agentId: String): ExternalChatState {
    // runCatching: what can't be read is as if the agent had said nothing of itself; the session's reopening asks it again.
    val info = run.info?.let { runCatching { AcpAgentInfo.parse(AcpConnection.JSON.parseToJsonElement(it)) }.getOrNull() }
    return copy(phase = ExternalPhase.Working(run.since, run.stopping), agent = info, steering = ExternalSteering.of(info, agentId), away = true, earlier = false)
}

/**
 * The saved runs of the chats ([KeptStore]) for [ExternalAgents]: the one a chat opens with, and what a deleted chat
 * leaves on its machine.
 */
internal class KeptChats(private val store: KeptStore, private val transcripts: ExternalTranscriptRows) {
    /** The run [transcript], as [chatId] opens with it, was saved with; null when no turn ran. */
    suspend fun of(chatId: String, transcript: ExternalTranscript?): KeptRun? = transcript?.kept?.takeIf { it > 0 }?.let { store.load(chatId, it) }

    /** [chatId] is deleted without having been opened: a turn that still runs from before Android ended Locus is stopped. */
    suspend fun stop(chatId: String, launcher: ExternalLauncher) {
        val row = transcripts.row(chatId)
        val run = row?.let { of(chatId, transcripts.read(chatId, it.transcript)) }
        val hostId = row?.hostId
        if (run != null && hostId != null) launcher.stopKept(chatId, run, ExternalWhere.Ssh(hostId, hostId, row.cwd))
    }
}
