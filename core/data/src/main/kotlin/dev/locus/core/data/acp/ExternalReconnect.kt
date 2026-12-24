package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.ssh.SshRefusedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * An SSH agent chat's reconnect after its connection dropped (docs/design/external-agents.md, "When the SSH connection
 * drops"), for its [ExternalAgentSession], which owns the connection: the chat shows
 * [ExternalPhase.Connecting.Step.RECONNECTING] from the drop until the session is open again, Locus gives up, or the
 * user cancels, whatever each attempt is doing meanwhile.
 *
 * - [run], in the session's connect job, waits for the cut turn's coroutine, then makes an [attempt] at once and after
 *   each of [ExternalLinkTimings.pauses]; a network switch ends a pause at once and starts the pauses over. After
 *   [ExternalLinkTimings.limit] since the drop it gives up ([giveUp]).
 * - An attempt whose failure is worth another try ([worthRetry]) leaves the chat reconnecting; any other failure ends it
 *   with its own problem, as a start that failed.
 * - Before any start the program the dropped connection left running is stopped ([stopLeft]): two copies of an agent
 *   must never work in one folder on one session (and Codex refuses to load a session another process holds).
 * - The foreground service is held ([hold]) from the drop to the end when a turn was cut or a message waits, and let go
 *   once, however it ends.
 */
internal class ExternalReconnect(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ExternalChatState>,
    private val where: ExternalWhere,
    private val launcher: ExternalLauncher,
    private val switches: StateFlow<Long>,
    private val timings: ExternalLinkTimings,
    private val onBusy: (Boolean) -> Unit,
    /** One start of the agent, as the session makes it: still [active] after it when it failed in a way worth another try. */
    private val attempt: suspend () -> Unit,
    /** Ends the loop ([relaunch]'s job) and stops whatever its attempt has started, without a word. */
    private val stopAttempt: suspend () -> Unit,
    /** The chat stops with [ExternalProblem.SshDropped]: a waiting message not sent, the queue held. */
    private val giveUp: () -> Unit,
    /** Runs [run] as the session's connect job, after the turn given (the one cut, if any). */
    private val relaunch: (Job?) -> Unit,
    /** Saves the chat's transcript and queue as the drop left them. */
    private val saved: () -> Unit,
) {
    /** The program the dropped connection ran, still to be stopped before the next start. */
    @Volatile var left: RemoteProgram? = null
        private set

    /** A turn was cut by a drop and what was missed of it isn't picked up yet: the next session/load merges it. */
    @Volatile var pickUp = false

    /** When the drop (or the reconnect started again) was, by [ExternalLinkTimings.now]. */
    @Volatile private var since = 0L

    /** The loop that lets the foreground service go when it ends; null while one hands over to the next. */
    @Volatile private var owner: Job? = null
    private val controls = Mutex()

    /** The foreground service, held while reconnecting with a cut turn or a waiting message. */
    val busy = ExternalBusyHold(onBusy)

    val active: Boolean get() = state.value.reconnecting

    /** A message now waits for the session (the user sent one while reconnecting): it holds the foreground service too. */
    fun waiting() {
        if (active && state.value.queued != null) busy.hold()
    }

    /**
     * The turn running now saw its connection end with [end]: true for a drop, which holds the foreground service from
     * here (before the turn lets it go) unless the user was stopping the turn.
     */
    fun cutBy(end: AcpEnd?): Boolean {
        if (!where.drops(end)) return false
        // Either side may see the drop first: the turn still runs here, or the chat is reconnecting with it cut already.
        val s = state.value
        if ((s.phase as? ExternalPhase.Working)?.stopping == false || (s.reconnecting && s.cutOff != null)) busy.hold()
        return true
    }

    /**
     * The connection ended with [end] on [transport], [outgoing] the message on its way: a drop turns the chat to
     * reconnecting ([droppedWith]), saved, and reconnects once [turn] (the turn it cut) ended; true then. Once: false when
     * it's reconnecting already.
     */
    fun dropped(end: AcpEnd?, transport: AcpTransport, outgoing: ExternalUnsent?, turn: Job?): Boolean {
        var turned = false
        var cut = false
        var waiting = false
        if (where.drops(end)) {
            // An attempt's own program too, when its connection dropped as it started.
            transport.program?.let { left = it }
            state.update { s ->
                turned = !s.reconnecting
                cut = (s.phase as? ExternalPhase.Working)?.stopping == false
                waiting = s.queued != null
                if (turned) s.droppedWith(outgoing, transport.kept.whyCut()) else s
            }
        }
        if (turned) {
            if (cut) pickUp = true
            // A loop still ending (the session had just opened) hands its hold over to the one that follows.
            owner = null
            if (cut || waiting) busy.hold()
            since = timings.now()
            saved()
            relaunch(turn)
        }
        return turned
    }

    /** Reconnecting stops for another one (Reconnect while reconnecting): the foreground service stays held for it. True while reconnecting. */
    fun handOver(): Boolean {
        if (!active) return false
        owner = null
        return true
    }

    /** The chat reconnects (again) from the first try: opening it after a drop, or Reconnect while reconnecting. */
    fun again() {
        owner = null
        since = timings.now()
        state.update { it.copy(phase = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.RECONNECTING)) }
        if (pickUp) busy.hold()
        relaunch(null)
    }

    /** Reconnect and Cancel, one at a time: two taps never make two loops, nor stop each other half way. */
    fun control(act: suspend () -> Unit) {
        scope.launch { controls.withLock { act() } }
    }

    /** Cancel while reconnecting: it ends as giving up does, the waiting message not sent and the queue held. */
    suspend fun halt() = controls.withLock {
        if (active) stopAttempt()
        // Not when the session opened just before: then there's nothing left to cancel.
        if (active) {
            giveUp()
            busy.release()
        }
    }

    /** The attempts, until one opens the session (or ends with a problem of its own) or [ExternalLinkTimings.limit] passed. */
    suspend fun run(turn: Job?) {
        val self = currentCoroutineContext()[Job]
        owner = self
        try {
            // The cut turn ends first: its receipt, its save, and the foreground hold handed over.
            turn?.join()
            val remaining = { timings.limit - (timings.now() - since).milliseconds }
            var next = 0
            attempt()
            while (active && remaining().isPositive()) {
                val switched = switches.switchedWithin(minOf(timings.pauses[next], remaining()))
                next = if (switched) 0 else (next + 1).coerceAtMost(timings.pauses.lastIndex)
                // A switch tries at once, even at the very end; else only within the limit.
                if (switched || remaining().isPositive()) attempt()
            }
            if (active) giveUp()
        } finally {
            if (owner === self) busy.release()
        }
    }

    /**
     * Whether session/load or session/resume failing with [e] must not become a new session: never for Codex's "another
     * process holds it" or a connection that ended, and while reconnecting not unless the user never sent anything here
     * ([nothingSent]) and it isn't worth another try either.
     */
    fun keepsSession(e: Throwable, nothingSent: Boolean): Boolean =
        activeWriter(e) || (where is ExternalWhere.Ssh && e is AcpClosedException) || (active && (!nothingSent || worthRetry(e)))

    /** Before any start: the program a dropped connection left running is stopped, then forgotten. Throws as a launch would. */
    suspend fun stopLeft() {
        val program = left ?: return
        val machine = where as? ExternalWhere.Ssh ?: return
        launcher.stopLeft(program, machine)
        left = null
    }

    /**
     * [transcript] once the session is open again after a drop that cut a turn: what was missed merged in from [replay]
     * (session/load's, [withMissed]), or a note that the agent can't send it (null: it could only resume).
     */
    fun pickedUp(transcript: ExternalTranscript, replay: ExternalTranscript?): ExternalTranscript {
        pickUp = false
        return if (replay == null) {
            transcript.notice(ExternalItem.Notice.Kind.RESUMED_WITHOUT_MISSED)
        } else {
            transcript.withMissed(replay).settle().notice(ExternalItem.Notice.Kind.RESUMED)
        }
    }
}

/**
 * A message waits for the session ([ExternalChatState.queued]) and [start] is what runs for it. That may be a start already
 * past the point where it takes the message along (just refused, given up or stopped): once it's over, a message that still
 * waits gets a start of its own ([connect]), or goes ([send]) when the session opened. After a sign-in it goes by itself.
 */
internal fun CoroutineScope.afterStart(start: Job?, state: StateFlow<ExternalChatState>, reconnect: ExternalReconnect, send: () -> Unit, connect: () -> Unit) {
    launch {
        start?.join()
        reconnect.control {
            val now = state.value
            when {
                now.queued == null || now.phase is ExternalPhase.SignIn -> Unit
                now.phase == ExternalPhase.Ready -> send()
                else -> connect()
            }
        }
    }
}

/** The foreground service ([ExternalAgentSession]'s onBusy) held once and let go once, however often either is asked. */
internal class ExternalBusyHold(private val onBusy: (Boolean) -> Unit) {
    private val holding = AtomicBoolean(false)

    fun hold() {
        if (holding.compareAndSet(false, true)) onBusy(true)
    }

    fun release() {
        if (holding.compareAndSet(true, false)) onBusy(false)
    }
}

/** Whether a connection to [this] that ended with [end] dropped: Locus reconnects to a machine, never to the phone's Linux. */
private fun ExternalWhere.drops(end: AcpEnd?) = this is ExternalWhere.Ssh && end is AcpEnd.Disconnected

/** Whether opening a chat here that stopped with [problem] reconnects by itself: a drop, or a machine that couldn't be reached. */
internal fun ExternalWhere.reconnectsAfter(problem: ExternalProblem?): Boolean =
    this is ExternalWhere.Ssh && (problem == ExternalProblem.SshDropped || problem == ExternalProblem.SshAway(null) || (problem is ExternalProblem.SshFailed && !problem.refused))

/** Waits [pause]; true when the phone switched networks ([this] went up) first. */
private suspend fun StateFlow<Long>.switchedWithin(pause: Duration): Boolean {
    val seen = value
    return withTimeoutOrNull(pause) { first { it != seen } } != null
}

/**
 * The chat as the drop leaves it: reconnecting, the queue held. A turn that ran is settled with
 * [ExternalItem.Notice.Kind.DROPPED] and kept as [ExternalChatState.cutOff] ([outgoing] its message), never sent again
 * by itself; one the user was stopping gets [ExternalItem.Notice.Kind.STOPPED] instead. An idle chat changes nothing
 * else. A message that waited for the session ([ExternalChatState.queued]) still waits.
 */
internal fun ExternalChatState.droppedWith(outgoing: ExternalUnsent?, why: Pair<ExternalItem.Notice.Kind, String?> = DROPPED): ExternalChatState {
    val working = phase as? ExternalPhase.Working
    val reconnecting = copy(phase = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.RECONNECTING)).holdQueue()
    return when {
        working == null -> reconnecting
        working.stopping -> reconnecting.copy(transcript = transcript.settle().notice(ExternalItem.Notice.Kind.STOPPED))
        else -> reconnecting.copy(transcript = transcript.settle().notice(why.first, why.second), cutOff = cutOffOf(outgoing))
    }
}

private val DROPPED = ExternalItem.Notice.Kind.DROPPED to null

/** Why a turn was cut, as its notice says it: the connection, or the machine that stopped a kept agent. */
private fun KeptLink?.whyCut(): Pair<ExternalItem.Notice.Kind, String?> = when (this?.stopped) {
    KeptStop.LIMIT -> ExternalItem.Notice.Kind.KEPT_LIMIT to this.limit.inWholeHours.toString()
    KeptStop.DISK -> ExternalItem.Notice.Kind.KEPT_DISK to null
    null -> DROPPED
}

/**
 * A turn that ran on a kept agent when Android ended Locus can't be attached to again: it's a turn cut by a drop, so the
 * session's start that follows picks up what was missed.
 */
internal fun ExternalReconnect.lostTurn(state: MutableStateFlow<ExternalChatState>) {
    pickUp = true
    state.update { it.copy(transcript = it.transcript.settle().notice(ExternalItem.Notice.Kind.DROPPED), cutOff = it.cutOffOf(null)) }
}

/** The cut turn's message: [outgoing] when Locus has it, else the last bubble (Retry sends without one). */
internal fun ExternalChatState.cutOffOf(outgoing: ExternalUnsent?): ExternalCutOff {
    val keys = outgoing?.keys?.takeIf { it.isNotEmpty() } ?: listOfNotNull(transcript.turnKey)
    val bubbles = transcript.items.filterIsInstance<ExternalItem.User>().filter { it.key in keys }
    return ExternalCutOff(outgoing?.text ?: bubbles.joinToString("\n\n") { it.text }, outgoing?.blocks.orEmpty(), bubbles.flatMap { it.attachments })
}

/** The methods whose timeout is worth another try after a drop: the new connection may simply have been slow. */
private val RETRIED = setOf("initialize", "session/load", "session/resume")

/** Codex's word that another process still holds the session (codex-acp, `thread-active-writer.test.ts`). */
private const val ACTIVE_WRITER = "thread_active_writer"

/**
 * Whether a reconnect's attempt that failed with [e] is worth another: the machine couldn't be reached or the link broke,
 * initialize or session/load didn't answer in time, or Codex still sees the old program. Not a machine that refused
 * ([SshRefusedException]), a sign-in, a program missing or ended, another protocol version, or any other agent error.
 */
internal fun worthRetry(e: Throwable): Boolean = when (e) {
    is SshRefusedException -> false
    is ToolException, is java.io.IOException -> true
    is AcpClosedException -> e.end is AcpEnd.Disconnected
    is AcpTimeoutException -> e.method in RETRIED
    else -> activeWriter(e)
}

/** Codex refused session/load or session/resume because another process still holds the session (-32600, `data.reason`). */
internal fun activeWriter(e: Throwable): Boolean =
    e is AcpException && ((e.data as? JsonObject)?.get("reason") as? JsonPrimitive)?.content == ACTIVE_WRITER
