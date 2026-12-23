package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.ssh.SshRefusedException
import dev.locus.core.linux.LinuxNotInstalledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a chat's session tells Locus's work around a turn (docs/design/external-agents.md, "After a turn"): the
 * chat's title, the turn's receipt and the project's recency. Called on the session's own threads; each must
 * return at once (anything slow goes to its own coroutine).
 */
interface ExternalSessionEvents {
    /** The user's message went into the transcript. */
    fun sent(session: ExternalAgentSession) = Unit

    /** The agent named its session ([AcpUpdate.Title]: session_info_update, live or replayed). */
    fun titled(session: ExternalAgentSession, title: String) = Unit

    /**
     * Turn [turn] (unique across sessions) answering the user's message [turnKey] started; [usage] is the session's
     * usage as last reported.
     */
    fun turnStarted(session: ExternalAgentSession, turn: Long, turnKey: String?, usage: ExternalUsage?) = Unit

    /**
     * Turn [turn] ended with [outcome] ([detail]: the agent's or the connection's words); [usage] as reported by then.
     * It may come after the next turn started (the chat is ready before this is told), so it names its turn.
     */
    fun turnEnded(session: ExternalAgentSession, turn: Long, outcome: dev.locus.core.model.TaskOutcome, detail: String?, usage: ExternalUsage?) = Unit

    companion object {
        val NONE: ExternalSessionEvents = object : ExternalSessionEvents {}
    }
}

/** Starts an agent's program: in Locus's Linux, over SSH, or a fake in tests. */
fun interface ExternalLauncher {
    suspend fun launch(command: String, where: ExternalWhere, scope: CoroutineScope): AcpTransport

    /**
     * Stops [program], an agent a dropped connection left running on the machine [where] ([ExternalReconnect]), before the
     * chat starts its agent again; throws when the machine can't be reached or refuses.
     */
    suspend fun stopLeft(program: RemoteProgram, where: ExternalWhere.Ssh) = Unit
}

/** Where an external chat's transcript and session id are kept. */
interface ExternalChatStore {
    suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript)
    suspend fun saveSession(chatId: String, sessionId: String?)

    /** The chat's queued messages ([ExternalChatState.queue]), kept across a restart; empty clears them. */
    suspend fun saveQueue(chatId: String, queue: List<ExternalQueued>) = Unit
}

/**
 * The project's files, for an agent on the phone (fs/read_text_file, fs/write_text_file): confined to the
 * session's folder, and writes recorded as the turn's changes. Throws [AcpException] to refuse.
 */
interface ExternalFiles {
    suspend fun read(chatId: String, cwd: String, path: String, line: Int?, limit: Int?): String
    suspend fun write(chatId: String, cwd: String, path: String, content: String, turnKey: String, callId: String)

    /** A file that controls the agent or the project's tooling (hooks, agent settings, MCP config): Locus asks first. */
    fun asksFirst(cwd: String, path: String): Boolean
}

/**
 * One external-agent chat's connection: starts the agent, speaks ACP with it ([AcpClient]), and keeps the
 * chat's [state]. Its own coroutine scope ends with [dispose].
 *
 * - [send] while offline starts the agent and sends once it's ready; [reconnect] picks the session up
 *   again with session/load when the agent supports it, else starts a new one and says so.
 * - An SSH connection that drops is reconnected by itself ([ExternalReconnect]), its link watched ([ExternalLinkWatch]).
 * - [stop] sends session/cancel, answers waiting permission requests "cancelled" (the spec requires it),
 *   and if the agent hasn't ended the turn within [stopGrace], stops its program.
 * - [close] stops the program (the chat was left with nothing running, or deleted).
 */
// One object owns the chat's connection, turn and permission state so each change happens under one lock and one
// state flow; splitting it would spread that state across classes that must stay in step.
@Suppress("TooManyFunctions")
class ExternalAgentSession(
    val chatId: String,
    val spec: ExternalAgentSpec,
    val where: ExternalWhere,
    initial: ExternalTranscript,
    private var sessionId: String?,
    private val launcher: ExternalLauncher,
    private val store: ExternalChatStore,
    private val files: ExternalFiles?,
    parent: CoroutineScope,
    /** Told when a turn starts (true) and ends (false): the foreground service holds the process meanwhile. */
    private val onBusy: (Boolean) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    /** How long initialize may take: an agent that doesn't answer it at all is broken, not busy. */
    private val handshakeTimeout: Duration = 30.seconds,
    /** How long session/new and session/load may take. A turn itself has no limit. */
    private val sessionTimeout: Duration = 45.seconds,
    /** How long an agent-handled `authenticate` may take: the agent may be waiting for the user in a browser. */
    private val authTimeout: Duration = 3.minutes,
    /**
     * Whether the agent's sign-in is in place where it runs ([ExternalAgentSpec.credentialCheck]): true,
     * false, or null when Locus can't tell. Asked before session/new on the phone, and after a timeout anywhere.
     */
    private val signedIn: suspend () -> Boolean? = { null },
    private val stopGrace: Duration = 10.seconds,
    private val persistDelayMs: Long = 1_500,
    /** Runs the agent's terminal commands (terminal/create), for an agent on the phone; null: terminals aren't offered. */
    private val terminalStarter: TerminalStarter? = null,
    /** Why the project's rules block a command (as Locus's own run_command), or null. */
    private val blockReason: suspend (String) -> String? = { null },
    /** Saves the files and pictures the agent sends inline; null: they show as missing (tests). */
    private val media: ExternalMediaSink? = null,
    /** What the agent says about its plan in passing (a Claude window after a turn, Kiro's credits per turn). */
    private val onQuota: (QuotaSignal) -> Unit = {},
    /** Messages queued before Locus last stopped: shown, held back until the user sends them ([ExternalChatState.queueHeld]). */
    initialQueue: List<ExternalQueued> = emptyList(),
    /** The chat's title, receipts and project, kept by [ExternalAgents]; nothing in tests that don't need them. */
    private val events: ExternalSessionEvents = ExternalSessionEvents.NONE,
    /** The phone's default-network switches ([dev.locus.core.llm.NetworkSwitches.generation]): an SSH link is checked after each. */
    private val networkSwitches: StateFlow<Long> = MutableStateFlow(0L),
    /** The SSH link's checks and the reconnect's pauses. */
    private val linkTimings: ExternalLinkTimings = ExternalLinkTimings(),
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    // A message left not sent last time is still not sent (its bubbles are marked in the saved transcript).
    // A session picked from the agent's list has an id and no transcript yet: its earlier messages are still to come.
    private val _state = MutableStateFlow(
        ExternalChatState(
            transcript = initial,
            unsent = ExternalUnsent.of(initial),
            earlier = sessionId != null && initial.items.isEmpty(),
            queue = initialQueue,
            queueHeld = initialQueue.isNotEmpty(),
        ),
    )
    private val turnLog = ExternalTurnLog(this, events)
    private val titleNotes = ExternalTitleNotes(_state) { persistSoon() }
    private val switches = ExternalSessionSwitches(scope, _state)
    private val outbox = ExternalOutbox(chatId, scope, _state, store, clock, persistTranscript = { persistNow() })
    private val questionDesk = ExternalQuestionDesk { qs -> _state.update { it.copy(questions = qs) } }
    private val reconnect: ExternalReconnect = ExternalReconnect(
        scope, _state, where, launcher, networkSwitches, linkTimings, onBusy,
        attempt = { quiet = true; start() }, stopAttempt = { connectJob?.cancelAndJoin(); if (_state.value.reconnecting) quietly(client) }, giveUp = { offline(ExternalProblem.SshDropped) },
        relaunch = { turn -> connectJob.let { before -> connectJob = scope.launch { before?.cancelAndJoin(); reconnect.run(turn) } } }, saved = { outbox.save(); scope.launch { persistNow() } },
    )

    /** The reply and thought being streamed, joined before they reach [_state] ([ExternalChunks]). */
    private val chunks = ExternalChunks(_state, scope)

    /** The message on its way (sent, or waiting for the agent to start): what becomes [ExternalChatState.unsent] if it can't go. */
    @Volatile private var outgoing: ExternalUnsent? = null

    /** The agent's id for the session this chat is in; null before the first one opened. */
    val sessionIdNow: String? get() = sessionId
    val state: StateFlow<ExternalChatState> = _state.asStateFlow()

    private val lock = Mutex()
    private val saving = Mutex()
    private var client: AcpClient? = null

    /** The running client's terminals; a new set with each start. */
    @Volatile private var terminals: ExternalTerminals? = null
    private var connectJob: Job? = null
    private var turnJob: Job? = null

    /** The session/prompt running now, done when it's answered: Stop waits for this one, not the turns the queue chains after it. */
    @Volatile private var promptEnd: Job? = null
    private var persistJob: Job? = null
    private val permissionDesk = ExternalPermissionDesk(_state)
    private val writes = AtomicLong(0)

    /**
     * session/load replays the history as updates: Locus already has it, so they're not shown twice. A session
     * opened from the agent's list has no transcript in Locus yet: its replay is the transcript, built apart in
     * [history] and shown once when the load ends (one state change and one save, however long the history).
     */
    @Volatile private var replaying = false
    @Volatile private var history: ExternalReplay? = null

    /** Updates replayed by the running session/load, for its timing line. */
    @Volatile private var replayed = 0

    /** The start running was asked for by opening the chat: picking the session up again isn't news then. */
    @Volatile private var quiet = false

    /** Set while Locus itself ends the connection, so its end isn't reported as a problem. */
    @Volatile private var closing = false

    /** Starts the agent if it isn't running or starting. */
    fun connect() = connect(onOpen = false)

    private fun connect(onOpen: Boolean) {
        reconnect.waiting()
        if (client?.connection?.isOpen == true || connectJob?.isActive == true) return
        quiet = onOpen
        connectJob = scope.launch { start() }
    }

    /**
     * The chat opened: the agent starts in the background, picking the session up again, so the user never has to
     * press Reconnect for it. Not when it's running or starting, waits for a sign-in, or stopped with a problem
     * (that stays, with its own action, until the user acts on it), except a dropped SSH connection or a machine that
     * couldn't be reached: those reconnect by themselves again.
     */
    fun connectOnOpen() {
        val phase = _state.value.phase
        if (phase is ExternalPhase.Offline && phase.problem == null) connect(onOpen = true)
        if (phase is ExternalPhase.Offline && where.reconnectsAfter(phase.problem) && connectJob?.isActive != true) reconnect.again()
    }

    /** Set by [reconnect] with `anyway`: the next start doesn't ask [signedIn] first (Locus's check may be wrong). */
    @Volatile private var skipCheck = false

    /**
     * Stops the running agent and starts it again, resuming the session when it can. A message waiting
     * for a sign-in ([ExternalChatState.queued]) is sent once the session is open. [anyway]: start
     * without checking the sign-in first, for when the user knows better than the check.
     */
    fun reconnect(anyway: Boolean = false) {
        reconnect.control {
            // While reconnecting: from the first try again, the foreground service still held.
            val again = reconnect.handOver()
            shutdown()
            skipCheck = anyway
            if (again) reconnect.again() else connect(onOpen = false)
        }
    }

    /**
     * Sends [text] as the next prompt; starts the agent first when it isn't running. [preface] goes to the
     * agent before it without showing in the transcript (Locus's note that the user undid some of its writes).
     */
    fun send(text: String, preface: String? = null) = send(text, emptyList(), emptyList(), preface)

    /**
     * Sends [text] with [blocks] (files as resource links or their text, pictures) after it; [attachments] is
     * how the user's bubble shows them. A message of pictures or files alone is sent too.
     */
    fun send(text: String, blocks: List<AcpPromptBlock>, attachments: List<ExternalAttachment>, preface: String? = null) {
        val prompt = text.trim()
        if (prompt.isEmpty() && blocks.isEmpty()) return
        // The agent is busy, or the message before is still waiting for it: this one waits its turn.
        if (_state.value.working || _state.value.queued != null) return outbox.enqueue(prompt, blocks, attachments, preface)
        // A message that wasn't sent goes first, then the queue held back: every bubble shows, so the agent gets them all.
        var message: ExternalUnsent? = null
        _state.update { s -> s.sending(prompt, clock(), attachments) { key -> ExternalUnsent(listOfNotNull(key), prompt, preface, blocks) }.let { (after, m) -> message = m; after } }
        persistSoon()
        outbox.save()
        events.sent(this)
        message?.let(::go)
    }

    /**
     * Changes queued message [id] to [text] before it goes; one that already went (or that the agent has, steered)
     * can't change any more, so [text] goes as a new message, as the normal chat does.
     */
    fun editQueued(id: String, text: String) {
        if (!outbox.edit(id, text)) send(text)
    }

    /** Takes queued message [id] back, while it's still Locus's (not steered to the agent). */
    fun removeQueued(id: String) = outbox.change { it.removed(id) }

    /** Drops every queued message that's still Locus's (the not-sent banner's Discard). */
    fun discardQueue() = outbox.change { it.discarded() }

    /**
     * Queued message [id] now: steered into the running turn when the agent takes that ([ExternalChatState.steers]),
     * else Stop & send: session/cancel, and once the agent ends the turn as cancelled, the queue goes.
     */
    fun sendNow(id: String) {
        val s = _state.value
        val item = s.sendable(id) ?: return
        val c = client ?: return
        val session = sessionId
        if (s.steers(item) && session != null) outbox.steerer.steer(c, session, item) else outbox.stopAndSend(::stopTurn)
    }

    /** Sends [message] now when the session is open, else once the agent has started. */
    private fun go(message: ExternalUnsent) {
        outgoing = message
        if (_state.value.phase == ExternalPhase.Ready) {
            runPrompt(message.wire, message.blocks)
        } else {
            _state.update { it.copy(queued = message.wire, queuedBlocks = message.blocks) }
            connect()
        }
    }

    /** Sends the message that wasn't sent ([ExternalChatState.unsent]) again, starting the agent when it isn't running. */
    fun resend() {
        val now = _state.value
        if (now.working || now.queued != null) return
        // The queue held back goes with it, after it.
        var message: ExternalUnsent? = null
        _state.update { s -> s.resending().let { (after, m) -> message = m; after } }
        persistSoon()
        outbox.save()
        message?.let(::go)
    }

    /** Drops the message that wasn't sent, its bubble too (the agent never saw it); returns its text, for the box. */
    fun discardUnsent(): String? {
        val unsent = _state.value.unsent ?: return null
        _state.update { s -> s.copy(unsent = null, transcript = s.transcript.copy(items = s.transcript.items.filterNot { it.key in unsent.keys })) }
        persistSoon()
        return unsent.text
    }

    /**
     * The waiting message didn't go (the start failed, or Stop): kept as [ExternalChatState.unsent], every bubble in it
     * marked not sent in the transcript (saved, so it says so after a restart too).
     */
    private fun ExternalChatState.queuedUnsent(): ExternalChatState {
        if (queued == null) return this
        return notSent(outgoing).also {
            outgoing = null
            persistSoon()
        }
    }

    /** Stop: cancels the turn; stops the program if the agent doesn't end it in time. Queued messages stay, held back. */
    fun stop() {
        outbox.sendAfterStop = false
        stopTurn()
    }

    private fun stopTurn() {
        val phase = _state.value.phase
        // Cancel while reconnecting: it ends as giving up does.
        if (reconnect.active) {
            reconnect.cancel()
        } else if (phase is ExternalPhase.Connecting || _state.value.queued != null) {
            _state.update { it.queuedUnsent().holdQueue() }
            scope.launch { shutdown() }
            return
        }
        if (phase !is ExternalPhase.Working || phase.stopping) return
        turnLog.stopPressed()
        _state.update { it.copy(phase = phase.copy(stopping = true)) }
        cancelPermissions()
        val stopped = promptEnd ?: turnJob
        scope.launch {
            val c = client ?: return@launch
            val id = sessionId ?: return@launch
            runCatching { c.cancel(id) }
            val ended = withTimeoutOrNull(stopGrace) { stopped?.join() }
            if (ended == null && stopped?.isActive == true) {
                // The agent didn't end the turn: stop its program.
                outbox.sendAfterStop = false
                shutdown()
                _state.update { it.copy(transcript = it.transcript.settle().notice(ExternalItem.Notice.Kind.STOPPED)) }
                persistNow()
            }
        }
    }

    /**
     * The user's answer to permission request [id]: one of the agent's option ids, or null to cancel it. False when
     * it no longer waits (answered in the chat or a notification already, or the turn ended).
     */
    fun answer(id: Long, optionId: String?): Boolean = permissionDesk.answer(id, optionId)

    /** The user's [answer] to the agent's question [id] ([ExternalChatState.questions]); false when it no longer waits. */
    fun answerQuestion(id: Long, answer: AcpElicitAnswer): Boolean = questionDesk.answer(id, answer)

    /** Closes the card of a link the user opened from question [id]. */
    fun dismissQuestion(id: Long) = questionDesk.dismiss(id)

    fun setMode(modeId: String) {
        val c = client ?: return
        sessionId?.let { switches.mode(c, it, modeId) }
    }

    /**
     * Sets the session's option [id] to [value] (a select's value id, or "true"/"false"). Shown at once; the
     * agent's answer then gives every option as it stands (a new model may have other effort levels), and a
     * refusal puts the option back.
     */
    fun setOption(id: String, value: String) {
        val c = client ?: return
        sessionId?.let { switches.option(c, it, id, value) }
    }

    /**
     * The agent's earlier sessions in this chat's folder (session/list), a page at a time; starts the agent
     * first when it isn't running. Throws when the agent can't list them or doesn't start.
     */
    suspend fun listSessions(cursor: String? = null): AcpSessionPage {
        val c = ready()
        if (_state.value.agent?.listSessions != true) throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: session/list")
        return c.listSessions(where.cwd, cursor, sessionTimeout)
    }

    /** The running client once the session is open, starting the agent if it isn't; throws when it doesn't open. */
    private suspend fun ready(): AcpClient {
        connect()
        val phase = _state.first { it.phase is ExternalPhase.Ready || it.phase is ExternalPhase.Working || it.phase is ExternalPhase.SignIn || (it.phase as? ExternalPhase.Offline)?.problem != null }.phase
        return client?.takeIf { phase is ExternalPhase.Ready || phase is ExternalPhase.Working } ?: throw AcpException(AcpException.INTERNAL_ERROR, "The agent isn't running.")
    }

    /** Stops a command the agent runs in a terminal (the tool row's Stop); the agent sees it end. */
    fun killTerminal(id: String) {
        val t = terminals ?: return
        scope.launch { runCatching { t.kill(id) } }
    }

    /**
     * Signs in with an agent-handled method (the agent does the login itself), then starts the session.
     * Starts the agent first when it was stopped (a sign-in found by Locus's check or a timeout stops it).
     */
    fun authenticate(methodId: String) {
        if (connectJob?.isActive == true) return
        connectJob = scope.launch {
            lock.withLock {
                val c = client?.takeIf { it.connection.isOpen } ?: launchAndGreet() ?: return@withLock
                _state.update { it.copy(phase = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.SIGN_IN)) }
                // runCatching: any failure to sign in or open the session is shown as the chat's problem.
                runCatching {
                    c.authenticate(methodId, authTimeout)
                    openSession(c, check = false)
                }.exceptionOrNull()?.let { e -> if (e is CancellationException) throw e else failed(e) }
            }
        }
    }

    /**
     * Stops the agent's program; the chat stays as it is. An agent that advertises session/close is told first, so it ends
     * the session's work and saves it before its program goes.
     */
    suspend fun close() {
        // Only when the session is open and idle: during a turn the close would end it as "cancelled", a Stop it wasn't, and
        // while starting or signing in the id may be one the agent hasn't opened (or is loading) in this run.
        client?.takeIf { it.connection.isOpen && _state.value.phase == ExternalPhase.Ready }?.closeQuietly(_state.value.agent, sessionId, CLOSE_TIMEOUT)
        shutdown()
        persistNow()
        outbox.saveNow()
    }

    /**
     * Deletes the agent's earlier session [id] (session/delete, where the agent offers it): it leaves the agent's list.
     * Never this chat's own session. Starts the agent first when it isn't running; throws when it can't delete.
     */
    suspend fun deleteSession(id: String) {
        require(id != sessionId) { "The chat's own session isn't deleted from here." }
        ready().deleteIfOffered(_state.value.agent, id, sessionTimeout)
    }

    /** [close], then ends everything this session runs. */
    suspend fun dispose() {
        close()
        reconnect.busy.release()
        scope.cancel()
    }

    private suspend fun start() = lock.withLock {
        val began = System.nanoTime()
        val announce = !quiet
        quiet = false
        val c = launchAndGreet() ?: return@withLock
        val check = !skipCheck
        skipCheck = false
        // runCatching: opening the session fails in many ways (timeout, the agent ending); all are reported, not thrown.
        runCatching { openSession(c, check, announce) }.exceptionOrNull()?.let { e -> if (e is CancellationException) throw e else lost(e, c) }
        AcpTimings.log(chatId, "ready", (System.nanoTime() - began) / AcpTimings.NANOS_PER_MS, _state.value.phase::class.simpleName.orEmpty())
    }

    /** Starts the agent's program and does the handshake; null (with the chat's problem shown) when either fails. */
    private suspend fun launchAndGreet(): AcpClient? {
        closing = false
        step(ExternalPhase.Connecting.Step.STARTING)
        // runCatching: a launch fails in many ways (Linux, SSH, the program); each becomes the chat's problem. A program a
        // dropped connection left running is stopped first.
        val transport = runCatching { reconnect.stopLeft(); AcpTimings.time(chatId, "spawn") { launcher.launch(spec.launchCommand(where), where, scope) } }.getOrElse { e ->
            if (e is CancellationException) throw e
            if (!(reconnect.active && worthRetry(e))) offline(launchProblem(e, where))
            return null
        }
        val watch = (where as? ExternalWhere.Ssh)?.let { ExternalLinkWatch(transport, networkSwitches, _state.map { s -> s.working }, linkTimings) }
        val c = AcpClient(watch ?: transport, scope, Host(), files = files != null, terminalAuth = where is ExternalWhere.Phone, terminals = terminalStarter != null, elicitation = true)
        client = c
        terminals = terminalStarter?.let { starter -> ExternalTerminals(scope, starter, where.cwd, blockReason, onChange = ::terminalChanged) }
        c.start()
        val watching = watch?.let { w -> scope.launch { w.run() } }
        scope.launch {
            val end = c.connection.awaitEnd()
            watching?.cancel()
            if (client === c) ended(end, transport)
        }
        // runCatching: the handshake's failures (timeout, version, the agent ending) are all reported, not thrown.
        return runCatching {
            step(ExternalPhase.Connecting.Step.HANDSHAKE)
            val info = AcpTimings.time(chatId, "initialize") { c.initialize(handshakeTimeout) }
            _state.update { it.copy(agent = info, steering = ExternalSteering.of(info, spec.id)) }
            c
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            lost(e, c)
            null
        }
    }

    /** [e] ended a start: a drop, or while reconnecting a failure worth another try ([worthRetry]), stops [c] quietly; anything else is the chat's problem. */
    private suspend fun lost(e: Throwable, c: AcpClient) {
        val dropped = e is AcpClosedException && reconnectAfter(e.end, c.transport)
        if (dropped || (reconnect.active && worthRetry(e))) quietly(c) else failed(e, c)
    }

    /** Stops [c] without a word: its end isn't the chat's (an attempt that failed, a start a drop took over). */
    private suspend fun quietly(c: AcpClient?) {
        if (client === c) client = null
        c?.let { withContext(NonCancellable) { runCatching { it.stop() } } }
    }

    /** The connection running [transport] ended with [end]: a drop turns the chat to reconnecting by itself (true). */
    private fun reconnectAfter(end: AcpEnd?, transport: AcpTransport) = !closing && reconnect.dropped(end, transport.program, outgoing, turnJob)

    /** The chat is at [step] of starting; while reconnecting it says only that, whatever the attempt is doing. */
    private fun step(step: ExternalPhase.Connecting.Step) = _state.update { it.copy(phase = ExternalPhase.Connecting(if (it.reconnecting) ExternalPhase.Connecting.Step.RECONNECTING else step)) }

    /**
     * session/load when there is one to resume and the agent can, else session/new; then the queued prompt.
     * With [check] on the phone, Locus first looks for the agent's sign-in, so an agent that would wait
     * for one instead of answering (Codex) never leaves the chat hanging. A session/new that times out
     * while the agent isn't signed in is a sign-in too, not a broken agent.
     */
    private suspend fun openSession(c: AcpClient, check: Boolean, announce: Boolean = true) {
        step(ExternalPhase.Connecting.Step.SESSION)
        val info = _state.value.agent
        val previous = sessionId
        val why = if (check) signInFirst(where, info, { AcpTimings.time(chatId, "auth-check") { signedIn() } }, spec.signInOptional) { AcpTimings.time(chatId, "auth/status") { c.authStatus(AUTH_STATUS_TIMEOUT) } } else null
        val start = if (why != null) {
            signIn(info, why, stop = where is ExternalWhere.Phone)
            null
        } else {
            previous?.takeIf { info?.loadSession == true || info?.resumeSession == true }?.let { resume(c, info, it, announce) } ?: newSession(c, info, previous)
        } ?: return
        sessionId = start.sessionId
        store.saveSession(chatId, start.sessionId)
        _state.update { it.copy(phase = ExternalPhase.Ready, modes = start.modes, options = start.options, earlier = false) }
        persistNow()
        sendWaiting()
    }

    /**
     * The message that waited for the session, and the ones queued after it, as one prompt: its bubble is in the
     * transcript already, theirs join it. It waited because the user sent it (or Retry, or a sign-in that interrupted
     * it), so a queue held back meanwhile (the reconnect for the sign-in stopped the agent) goes with it.
     */
    private fun sendWaiting() {
        val first = _state.value.queued ?: return
        var blocks = emptyList<AcpPromptBlock>()
        var waiting: ExternalUnsent? = null
        _state.update { s -> s.withWaiting().let { (after, w) -> waiting = w; blocks = s.queuedBlocks + w?.blocks.orEmpty(); after } }
        waiting?.let { w -> outgoing = outgoing?.then(w) }
        outbox.save()
        runPrompt(listOfNotNull(first, waiting?.wire).filter { it.isNotEmpty() }.joinToString("\n\n"), blocks)
    }

    /**
     * Picks [previous] up again; null when the agent couldn't (a new session follows). With a transcript,
     * session/resume when the agent has it (nothing replayed), else session/load with its replay left out.
     * Without one (a session picked from the agent's list), session/load, whose replay becomes the transcript;
     * a message typed meanwhile (the one waiting to go) isn't a transcript and goes after the replay.
     * [announce]: a "Resumed" note marks it (a reconnect), not when the chat was just opened.
     */
    private suspend fun resume(c: AcpClient, info: AcpAgentInfo?, previous: String, announce: Boolean): AcpSessionStart? {
        val waiting = outgoing?.keys.orEmpty().toSet()
        val empty = _state.value.transcript.items.all { it.key in waiting }
        // After a drop that cut a turn, session/load whenever the agent has it: its replay has what was missed.
        val replay = empty || reconnect.pickUp
        val load = info.loads(replay)
        replayed = 0
        replaying = true
        if (replay && load) history = ExternalReplay()
        if (empty && load) step(ExternalPhase.Connecting.Step.HISTORY)
        val began = System.nanoTime()
        return try {
            val opened = runCatching { c.reopen(chatId, previous, where.cwd, load, sessionTimeout) }
            // Not a new session in place of one the agent may still have: what that would lose is the user's.
            opened.exceptionOrNull()?.let { if (it is CancellationException || reconnect.keepsSession(it, empty)) throw it }
            opened.getOrNull()?.also { resumed(empty, load, announce) }
        } finally {
            endReplay(began)
        }
    }

    /** The session was picked up: a note when that's news, or the replayed history as the transcript. */
    private fun resumed(empty: Boolean, load: Boolean, announce: Boolean) {
        when {
            // What the cut turn did while the connection was down, merged in; never shown as the replay comes.
            !empty && reconnect.pickUp -> history.let { replay -> _state.update { it.copy(transcript = reconnect.pickedUp(it.transcript, replay?.result()?.takeIf { load })) } }
            !empty -> if (announce) add(ExternalItem.Notice.Kind.RESUMED)
            // A session picked from the agent's list that it can't replay: say its messages aren't shown.
            !load -> add(ExternalItem.Notice.Kind.RESUMED_WITHOUT_HISTORY)
            else -> showHistory()
        }
    }

    /** The replay is over (shown, skipped, or failed): its timing line, and the chat no longer waits for earlier messages. */
    private fun endReplay(began: Long) {
        val items = history?.result()?.items?.size
        replaying = false
        history = null
        _state.update { it.copy(earlier = false) }
        val detail = "updates=$replayed" + (items?.let { " items=$it" } ?: " skipped")
        AcpTimings.log(chatId, "replay", (System.nanoTime() - began) / AcpTimings.NANOS_PER_MS, detail)
    }

    /** The replayed history becomes the transcript, in one change; a message typed while it loaded follows it. */
    private fun showHistory() {
        val replay = history?.result()?.settle() ?: return
        _state.update { s -> s.copy(transcript = replay.thenWaiting(s.transcript)) }
    }

    /** session/new; null when the agent needs a sign-in first (shown), including one that timed out while not signed in. */
    private suspend fun newSession(c: AcpClient, info: AcpAgentInfo?, previous: String?): AcpSessionStart? = try {
        c.newSession(where.cwd, sessionTimeout).also { if (previous != null) add(ExternalItem.Notice.Kind.NEW_SESSION) }
    } catch (e: AcpException) {
        when {
            spec.wantsSignIn(e, signedIn) -> signIn(info)
            spec.noFreeModels(e, signedIn) -> signIn(info, ExternalPhase.SignIn.Why.NO_FREE_MODELS, stop = true)
            else -> throw e
        }
        null
    } catch (e: AcpTimeoutException) {
        // An agent that needs no sign-in doesn't wait for one: its timeout is its own failure.
        if (spec.signInOptional || signedIn() == true) throw e
        signIn(info, ExternalPhase.SignIn.Why.TIMED_OUT, stop = true, stderr = c.stderrTail())
        null
    }

    /** Sends the message the agent last answered with an error again ([ExternalChatState.failed]). */
    fun retry() {
        val failed = _state.value.failed ?: return
        if (_state.value.working || _state.value.queued != null) return
        // The queue held back by the error goes once the retried message is answered.
        _state.update { it.copy(failed = null, queueHeld = false) }
        outgoing = null
        if (_state.value.phase == ExternalPhase.Ready) {
            runPrompt(failed.prompt, failed.blocks)
        } else {
            _state.update { it.copy(queued = failed.prompt, queuedBlocks = failed.blocks) }
            connect()
        }
    }

    /** Closes the error banner ([ExternalChatState.failed]); the notice stays in the transcript. */
    fun dismissFailure() = _state.update { it.copy(failed = null) }

    /** Sends the message of the turn the connection dropped in ([ExternalChatState.cutOff]) again, as a new message of its own. */
    fun sendAgain() = _state.value.cutOff.let { cut -> if (cut != null) send(cut.text, cut.blocks, cut.attachments) }

    /** Closes the banner of the turn the connection dropped in; the notice stays in the transcript. */
    fun dismissCutOff() = _state.update { it.copy(cutOff = null) }

    /** The chat was left: reconnecting with no cut turn to pick up and no message waiting stops now (nothing would use it). */
    fun leaving() = if (reconnect.active && !reconnect.pickUp && _state.value.queued == null) stop() else Unit

    /**
     * Shows the sign-in. [stop]: the agent's program is stopped first (it was waiting for a sign-in rather
     * than answering, or Locus's check found none); signing in then starts it again. The queued message stays.
     */
    private suspend fun signIn(info: AcpAgentInfo?, why: ExternalPhase.SignIn.Why = ExternalPhase.SignIn.Why.AUTH_REQUIRED, stop: Boolean = false, stderr: String = "") {
        if (stop) shutdown()
        _state.update { it.copy(phase = spec.signInPhase(where, info, why, stderr)) }
    }

    private fun runPrompt(text: String, blocks: List<AcpPromptBlock> = emptyList()) {
        val c = client ?: return
        val id = sessionId ?: return
        _state.update { it.copy(phase = ExternalPhase.Working(clock())) }
        outbox.sendAfterStop = false
        // Set before the turn's coroutine runs, so a Stop straight away waits for this prompt.
        val first = Job().also { promptEnd = it }
        val firstTurn = turnLog.start(_state.value)
        // Held before this returns (a reconnect lets its own hold go right after) and, ATOMIC, always let go at the end.
        onBusy(true)
        turnJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            try {
                // A turn that ends with messages queued goes straight on with them: still busy, no "finished" between.
                var next: ExternalUnsent? = turn(c, id, ExternalUnsent(emptyList(), text, blocks = blocks), drained = false, firstTurn, first)
                while (next != null) next = turn(c, id, next, drained = true, turnLog.start(_state.value))
            } finally {
                onBusy(false)
                withContext(NonCancellable) { persistNow() }
            }
        }
    }

    /**
     * One session/prompt with [message] ([drained]: the queue, sent after the turn before); returns what goes next (the
     * queue, after end_turn or a Stop & send), or null.
     */
    private suspend fun turn(c: AcpClient, id: String, message: ExternalUnsent, drained: Boolean, turn: Long, end: CompletableJob = Job()): ExternalUnsent? {
        promptEnd = end
        // How the turn ended, for its receipt: cut off (the session was disposed) unless something below says otherwise.
        var outcome: Pair<dev.locus.core.model.TaskOutcome, String?> = dev.locus.core.model.TaskOutcome.INTERRUPTED to null
        try {
            // Text first (every agent takes it), then files and pictures. The turn's last chunks show before it ends.
            val stop = c.prompt(id, listOfNotNull(message.wire.takeIf { it.isNotEmpty() }?.let { AcpPromptBlock.Text(it) }) + message.blocks).also { chunks.flush() }
            outcome = ExternalTurnLog.outcomeOf(stop) to null
            // Settled, with its notice; the queue goes next ([ExternalOutbox.turnEnded]), or null.
            outgoing = null
            return outbox.turnEnded(stop, current = client === c).also { outgoing = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AcpClosedException) {
            // The connection's end is reported by its watcher; a Stop that had to end the program is still a Stop.
            outcome = turnLog.closed(turn)
            // Queued messages the agent died before answering at all didn't reach it, as far as anyone can tell: Not sent. After a
            // drop over SSH nobody can tell ([ExternalReconnect]), and the foreground service is held from here.
            if (!reconnect.cutBy(e.end) && drained) _state.update { it.unanswered(message) }
        } catch (e: AcpException) {
            outcome = dev.locus.core.model.TaskOutcome.FAILED to (ExternalFailure.readable(e.message.orEmpty()).ifBlank { null })
            turnFailed(e, message.wire, message.blocks)
        } finally {
            end.complete()
            turnLog.ended(turn, outcome, _state.value.transcript.usage)
        }
        return null
    }

    /** The agent answered the prompt with an error: a sign-in (the message goes again after it), or its words with Retry. */
    private suspend fun turnFailed(e: AcpException, text: String, blocks: List<AcpPromptBlock>) {
        if (spec.wantsSignIn(e, signedIn)) {
            // The message goes again once the user has signed in, and the queue after it.
            _state.update { it.copy(transcript = it.transcript.settle(), queued = text, queuedBlocks = blocks) }
            signIn(_state.value.agent)
        } else {
            // The agent's own words, with Retry (a suspended account, a quota): no sign-in would help. The queue waits.
            outgoing = null
            outbox.change { it.failedWith(ExternalFailure(ExternalFailure.readable(e.message.orEmpty()), text, blocks)) }
        }
    }

    /**
     * Notes [title] as the one Locus gave the chat by itself ([ExternalTitles.auto]), [fromAgent] when it's the agent's
     * own; saved with the transcript.
     */
    fun noteTitle(title: String, fromAgent: Boolean): ExternalTitles = titleNotes.note(title, fromAgent)

    /**
     * The rename to [noted] didn't happen after all: the title notes go back to [before], unless another title was
     * noted meanwhile (what the agent stored, [ExternalTitles.sent], is kept).
     */
    fun restoreTitles(noted: String, before: ExternalTitles) = titleNotes.restore(noted, before)

    /**
     * Sends the user's [title] to the agent with session/set_title (only when it advertises sessionCapabilities.title
     * and the session is open); returns the title it stored, or null when it can't or refused.
     */
    suspend fun pushTitle(title: String): String? {
        val c = client
        val id = sessionId
        if (c == null || id == null || _state.value.agent?.setTitle != true) return null
        val stored = runCatching { c.setTitle(id, title, sessionTimeout) }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        stored?.let(titleNotes::stored)
        return stored
    }

    /** Runs [block] for as long as this session lives (until [dispose]). */
    fun launchWhileOpen(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)

    private fun ended(end: AcpEnd?, transport: AcpTransport) {
        client = null
        cancelPermissions()
        scope.launch { closeTerminals() }
        // An attempt to reconnect sees its own connection's end; a drop reconnects by itself.
        if (reconnect.active || reconnectAfter(end, transport)) return
        if (closing || end == AcpEnd.Stopped) {
            _state.update { it.copy(phase = ExternalPhase.Offline(), transcript = it.transcript.settle()).holdQueue() }
        } else {
            val problem = problemOf(end, transport.stderrTail())
            _state.update { it.endedWith(problem, endDetail(end)).queuedUnsent().holdQueue() }
        }
        outbox.save()
        scope.launch { persistNow() }
    }

    private suspend fun failed(e: Throwable, c: AcpClient? = client) {
        val problem = failureProblem(e, c?.stderrTail().orEmpty())
        shutdown()
        offline(problem)
    }

    private fun offline(problem: ExternalProblem) {
        _state.update { it.copy(phase = ExternalPhase.Offline(problem)).queuedUnsent().holdQueue() }
        outbox.save()
    }

    private suspend fun shutdown() {
        val self = currentCoroutineContext()[Job]
        connectJob?.takeIf { it != self }?.cancel()
        val c = client ?: return
        closing = true
        client = null
        cancelPermissions()
        turnJob?.cancel()
        withContext(NonCancellable) { closeTerminals() }
        withContext(NonCancellable) { runCatching { c.stop() } }
        _state.update { it.copy(phase = ExternalPhase.Offline(), transcript = it.transcript.settle()).holdQueue() }
        outbox.save()
    }

    private fun cancelPermissions() {
        permissionDesk.cancelAll()
        // The agent's questions end with the turn the same way: answered "cancel".
        questionDesk.cancelAll()
    }

    /** A terminal's output or end, live in the chat. */
    private fun terminalChanged(view: ExternalTerminalView) {
        // Once it has ended, its output is kept in the tool call too, so a restart still shows it.
        _state.update { s -> s.copy(terminals = s.terminals + (view.id to view), transcript = if (view.running) s.transcript else s.transcript.withTerminal(view)) }
        if (!view.running) persistSoon()
    }

    /** Stops every terminal command and keeps how each ended in its tool call. */
    private suspend fun closeTerminals() {
        val t = terminals ?: return
        terminals = null
        t.closeAll().takeIf { it.isNotEmpty() }?.let { ended -> _state.update { it.withEnded(ended) } }
    }

    private fun add(kind: ExternalItem.Notice.Kind) = _state.update { it.copy(transcript = it.transcript.noted(kind)) }

    private fun persistSoon() {
        if (persistJob?.isActive == true) return
        persistJob = scope.launch {
            delay(persistDelayMs)
            persistNow()
        }
    }

    /**
     * One save at a time, each reading the state when it runs, so an older transcript never lands last (#533). With the
     * chunks still held: what's saved is everything the agent sent.
     */
    private suspend fun persistNow() = saving.withLock { runCatching { store.saveTranscript(chatId, chunks.flushed()) } }.let { }

    private inner class Host : AcpClientHost {
        override fun onUpdate(sessionId: String, update: AcpUpdate) {
            // Kiro read a steered message (into the transcript), or the turn ended first (it waits with the queue).
            if (update is AcpUpdate.Steering) return outbox.kiro(update)
            // The agent's name for the session counts however it comes, replayed or live: it's what the agent lists.
            if (update is AcpUpdate.Title) events.titled(this@ExternalAgentSession, update.title)
            // A replayed session's old usage says nothing about the plan now.
            if (!replaying) QuotaSignal.of(update)?.let(onQuota)
            if (replaying) replayed++
            // A replay Locus already has the transcript of changes nothing shown: its files aren't saved again.
            if (replaying && history == null && update.shown) return
            applyUpdate(saved(update))
        }

        override fun onNotification(method: String, params: kotlinx.serialization.json.JsonObject) {
            if (method == KIRO_METADATA) QuotaParsers.kiroMetering(params)?.let { onQuota(QuotaSignal.Credits(it)) }
            // A sign-out while the chat is idle shows the sign-in now; in one step, so updates apply in order and a message sent meanwhile isn't covered.
            if (method == AUTH_STATUS_UPDATE) _state.update { it.signedOut(AcpAuthStatus.parse(params), spec, where) }
            if (method == ELICITATION_COMPLETE) (params["elicitationId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let(questionDesk::complete)
        }

        override suspend fun elicit(request: AcpElicitation): AcpElicitAnswer = questionDesk.ask(request)

        // The bytes of a file or picture go to a file first ([saved]); the transcript keeps its path.
        private fun applyUpdate(update: AcpUpdate) {
            // A replay that becomes the transcript is built apart and shown once ([showHistory]): not a state change per chunk.
            val replay = history
            if (replay != null && update.shown) {
                replay.add(update)
                return
            }
            // More of the message being written waits to be joined: not a transcript copy and a state change per chunk.
            if (chunks.held(update)) return
            _state.update { it.with(update) }
            if (update is AcpUpdate.ToolCall || update is AcpUpdate.ToolCallUpdate || update is AcpUpdate.AgentFile) persistSoon()
        }

        private fun saved(update: AcpUpdate): AcpUpdate = update.savedBy(media, chatId)

        override suspend fun requestPermission(request: AcpPermissionRequest): String? {
            // The card shows the call as it stands: what the agent already said about it, with this request's details.
            var shown: AcpToolCall? = null
            _state.update { s ->
                val t = s.transcript.upsertTool(request.toolCall.id) { old -> (old?.apply(request.toolCall) ?: request.toolCall.toCall()).also { shown = it } }
                s.copy(transcript = t)
            }
            return permissionDesk.ask(shown ?: request.toolCall.toCall(), request.options, fromLocus = false)
        }

        override suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?): String {
            val f = files ?: throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: fs/read_text_file")
            return f.read(chatId, where.cwd, path, line, limit)
        }

        override suspend fun createTerminal(sessionId: String, request: AcpTerminalRequest): String = terminalsOrRefuse("terminal/create").create(request)

        override suspend fun terminalOutput(sessionId: String, terminalId: String): AcpTerminalOutput = terminalsOrRefuse("terminal/output").output(terminalId)

        override suspend fun waitForTerminalExit(sessionId: String, terminalId: String): AcpTerminalExit =
            terminalsOrRefuse("terminal/wait_for_exit").waitForExit(terminalId)

        override suspend fun killTerminal(sessionId: String, terminalId: String) = terminalsOrRefuse("terminal/kill").kill(terminalId)

        override suspend fun releaseTerminal(sessionId: String, terminalId: String) {
            val ended = terminalsOrRefuse("terminal/release").release(terminalId) ?: return
            _state.update { s -> s.copy(transcript = s.transcript.withTerminal(ended), terminals = s.terminals - terminalId) }
            persistSoon()
        }

        private fun terminalsOrRefuse(method: String) = terminals ?: throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: $method")

        override suspend fun writeTextFile(sessionId: String, path: String, content: String) {
            val f = files ?: throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: fs/write_text_file")
            if (f.asksFirst(where.cwd, path) && !permissionDesk.allowsWrite("locus-write-${writes.incrementAndGet()}", path, content)) {
                throw AcpException(AcpException.INTERNAL_ERROR, "The user didn't allow writing $path.")
            }
            val turn = _state.value.transcript.turnKey ?: "agent"
            f.write(chatId, where.cwd, path, content, turn, "acp-write-${writes.incrementAndGet()}")
        }
    }

    companion object {
        /** Locus's own option ids, for the question it asks before a write to the agent's settings. */
        const val ALLOW = "locus-allow"
        const val REJECT = "locus-reject"

        /** Kiro's own notification with the turn's context use and the credits it cost (kiro.dev/docs/cli/acp). */
        const val KIRO_METADATA = "_kiro.dev/metadata"



        /** The agent's word that a link opened from a question is done (protocol/v1/elicitation, "URL completion"). */
        const val ELICITATION_COMPLETE = "elicitation/complete"

        /** How a turn the agent ended with [stop] went, for its receipt. */
        internal fun outcomeOf(stop: AcpStopReason): dev.locus.core.model.TaskOutcome = ExternalTurnLog.outcomeOf(stop)

        /** What an agent's end means for the user. */
        fun problemOf(end: AcpEnd?, stderr: String): ExternalProblem = agentProblemOf(end, stderr)
    }
}

/** Exit status of a program the shell couldn't find. */
private const val NOT_FOUND = 127

/** 128 + SIGSYS (31): seccomp refused a system call ("Bad system call"). */
private const val SIGSYS_EXIT = 159

/** What a start or a session that failed with [e] means for the user; [tail] is the end of the agent's stderr. */
private fun failureProblem(e: Throwable, tail: String): ExternalProblem = when (e) {
    is AcpTimeoutException -> ExternalProblem.Timeout(tail, e.method)
    is TimeoutCancellationException -> ExternalProblem.Timeout(tail)
    is AcpVersionException -> ExternalProblem.Version(e.version)
    is AcpClosedException -> agentProblemOf(e.end, e.stderrTail)
    else -> ExternalProblem.Failed(e.message ?: e::class.simpleName.orEmpty(), tail)
}

/** Why the agent's program didn't start, for the user. */
private fun launchProblem(e: Throwable, where: ExternalWhere): ExternalProblem = when {
    e is LinuxNotInstalledException -> ExternalProblem.LinuxMissing(e.unavailableReason)
    e is ToolException && where is ExternalWhere.Ssh -> ExternalProblem.SshFailed(e.message.orEmpty(), refused = e is SshRefusedException)
    e is ToolException -> ExternalProblem.Failed(e.message.orEmpty())
    else -> ExternalProblem.Failed(e.message ?: e::class.simpleName.orEmpty())
}

private fun endDetail(end: AcpEnd?): String? = when (end) {
    is AcpEnd.Exited -> "exit ${end.code}"
    is AcpEnd.Signalled -> end.name
    is AcpEnd.Disconnected -> end.reason
    else -> null
}

/** What an agent's end means for the user ([ExternalAgentSession.problemOf]). */
private fun agentProblemOf(end: AcpEnd?, stderr: String): ExternalProblem = when {
    end is AcpEnd.Disconnected -> ExternalProblem.SshDropped
    stderr.contains("Bad system call", ignoreCase = true) || (end as? AcpEnd.Exited)?.code == SIGSYS_EXIT || (end as? AcpEnd.Signalled)?.name == "SYS" ->
        ExternalProblem.BadSystemCall(stderr)
    (end as? AcpEnd.Exited)?.code == NOT_FOUND || (stderr.contains(": not found") || stderr.contains("command not found")) && (end as? AcpEnd.Exited)?.code != 0 ->
        ExternalProblem.NotInstalled(null)
    end is AcpEnd.Exited -> ExternalProblem.Exited(end.code, stderr)
    end is AcpEnd.Signalled -> ExternalProblem.Failed("Stopped by signal ${end.name}", stderr)
    else -> ExternalProblem.Failed("The agent's connection ended.", stderr)
}
