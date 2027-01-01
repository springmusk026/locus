package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.agent.UndoNotes
import dev.locus.core.remote.SshRefusedException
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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

    /** [launch] for chat [chatId]: on an SSH machine the agent may then outlive its connection ([AcpTransport.kept]). */
    suspend fun launchFor(chatId: String, command: String, where: ExternalWhere, scope: CoroutineScope): AcpTransport = launch(command, where, scope)

    /** Goes on with the agent of chat [chatId] that [run] says works on [where]; it attaches by itself. Null: it can't. */
    suspend fun attach(chatId: String, run: KeptRun, where: ExternalWhere, scope: CoroutineScope): AcpTransport? = null

    /** Stops [run] of chat [chatId] on [where], now or when the machine can be reached. */
    suspend fun stopKept(chatId: String, run: KeptRun, where: ExternalWhere) = Unit

    /**
     * Stops [program], an agent a dropped connection left running on the machine [where] ([ExternalReconnect]), before the
     * chat starts its agent again; throws when the machine can't be reached or refuses.
     */
    suspend fun stopLeft(program: RemoteProgram, where: ExternalWhere.Ssh) = Unit

    /**
     * Stops whatever runs of chat [chatId]'s agent on [where], [program] included, over a connection of its own: true once
     * the machine says nothing of it is left. Throws when the machine can't be reached or refuses.
     */
    suspend fun stopAll(chatId: String, program: RemoteProgram?, where: ExternalWhere.Ssh): Boolean = true
}

/** Where an external chat's transcript and session id are kept. */
interface ExternalChatStore {
    suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript)
    suspend fun saveSession(chatId: String, sessionId: String?)

    /** The chat's queued messages ([ExternalChatState.queue]), kept across a restart; empty clears them. */
    suspend fun saveQueue(chatId: String, queue: List<ExternalQueued>) = Unit

    /** The run of the chat's kept agent, saved as [number] before the transcript that names it ([KeptStore]); null: none any more. */
    suspend fun saveKept(chatId: String, number: Long, run: KeptRun?) = Unit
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
    /** The run of a turn that was going on when Android ended Locus ([KeptStore]): the first start attaches to it. */
    savedRun: KeptRun? = null,
    /** The files the user undid that the agent hasn't been told about: they go with whatever is sent next, from anywhere. */
    private val undoNotes: UndoNotes = UndoNotes(),
    /** What the agent is told each time a session opens, when it takes such a text ([AgentBriefs]); null: nothing. */
    private val brief: suspend () -> String? = { null },
    /** Answers the agent's permission questions while Auto is on; null: they all come to the user. */
    auto: ExternalAuto? = null,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow(openedWith(initial, initialQueue, hasSession = sessionId != null))
    private val turnLog = ExternalTurnLog(this, events)
    private val kept = ExternalKept(chatId, store, initial.kept, savedRun)
    private val titleNotes = ExternalTitleNotes(_state) { persistSoon() }
    private val switches = ExternalSessionSwitches(scope, _state, spec.phoneModes.takeIf { where is ExternalWhere.Phone }) { persistSoon() }
    private val outbox = ExternalOutbox(chatId, scope, _state, store, clock, persistTranscript = { persistNow() }, undoNotes = undoNotes)
    private val questionDesk = ExternalQuestionDesk { qs -> _state.update { it.copy(questions = qs) } }
    private val reconnect: ExternalReconnect = ExternalReconnect(
        scope, _state, where, launcher, networkSwitches, linkTimings, onBusy,
        attempt = { quiet = true; start() }, stopAttempt = { connectJob?.cancelAndJoin(); if (_state.value.reconnecting) quietly(client) }, giveUp = { offline(ExternalProblem.SshDropped) },
        relaunch = { turn -> connectJob.let { before -> connectJob = scope.launch { before?.cancelAndJoin(); reconnect.run(turn) } } }, saved = { outbox.save(); scope.launch { persistNow() } },
    )

    /** The user's sends, in order, each with its files copied or uploaded first; they end with the session, not the screen. */
    val sends = SendGate(scope, onBusy) { _state.first { it.idle } }

    /** The reply and thought being streamed, joined before they reach [_state] ([ExternalChunks]). */
    private val chunks = ExternalChunks(_state, scope)
    private val saver = ExternalSaver(scope, persistDelayMs, kept, _state, chunks)

    /** The message on its way (sent, or waiting for the agent to start): what becomes [ExternalChatState.unsent] if it can't go. */
    @Volatile private var outgoing: ExternalUnsent? = null

    /** The agent's id for the session this chat is in; null before the first one opened. */
    val sessionIdNow: String? get() = sessionId
    val state: StateFlow<ExternalChatState> = _state.asStateFlow()

    private val lock = Mutex()
    private var client: AcpClient? = null

    private var connectJob: Job? = null
    private var turnJob: Job? = null

    /** The session/prompt running now, done when it's answered: Stop waits for this one, not the turns the queue chains after it. */
    @Volatile private var promptEnd: Job? = null
    private val permissionDesk = ExternalPermissionDesk(_state, auto) { persistSoon() }
    private val fileDesk = ExternalFileDesk(chatId, where.cwd, files, permissionDesk)
    private val terminals = ExternalTerminalDesk(_state, scope, terminalStarter, where.cwd, blockReason) { persistSoon() }
    private val replay = ExternalReplayDesk(chatId, _state)

    /** The start running was asked for by opening the chat: picking the session up again isn't news then. */
    @Volatile private var quiet = false

    /** Set while Locus itself ends the connection, so its end isn't reported as a problem. */
    @Volatile private var closing = false

    /** Starts the agent if it isn't running or starting. */
    fun connect() = connect(onOpen = false)

    private fun connect(onOpen: Boolean) {
        if (move.active) return _state.update { it.queuedUnsent() }
        reconnect.waiting()
        if (client?.connection?.isOpen == true || connectJob?.isActive == true) return
        quiet = onOpen
        connectJob = scope.launch { start() }
    }

    /** [prompt] with [blocks] waits for the session ([ExternalChatState.queued]), and the agent starts for it ([afterStart]). */
    private fun connectFor(prompt: String, blocks: List<AcpPromptBlock>) {
        _state.update { it.copy(queued = prompt, queuedBlocks = blocks) }
        connect()
        scope.afterStart(connectJob, _state, reconnect, ::sendWaiting) { connect() }
    }

    /**
     * The chat opened: the agent starts in the background, picking the session up again, so the user never has to
     * press Reconnect for it. Not when it's running or starting, waits for a sign-in, or stopped with a problem
     * (that stays, with its own action, until the user acts on it), except a dropped SSH connection or a machine that
     * couldn't be reached: those reconnect by themselves again.
     */
    fun connectOnOpen() {
        val phase = _state.value.phase
        // The work went on in another chat: this agent starts again only when the user writes here.
        if (_state.value.transcript.wentOn) return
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
        // The agent goes on without the connection: that is what's made again, not the agent.
        client?.transport?.kept?.takeIf { it.away.value }?.let { return it.tryNow() }
        reconnect.control {
            // While reconnecting: from the first try again, the foreground service still held.
            val again = reconnect.handOver()
            shutdown()
            skipCheck = anyway
            if (again) reconnect.again() else connect(onOpen = false)
        }
    }

    /** Sends [text] as the next prompt; starts the agent first when it isn't running. */
    fun send(text: String) = send(text, emptyList(), emptyList())

    /**
     * Sends [text] with [blocks] (files as resource links or their text, pictures) after it; [attachments] is
     * how the user's bubble shows them. A message of pictures or files alone is sent too.
     */
    fun send(text: String, blocks: List<AcpPromptBlock>, attachments: List<ExternalAttachment>) {
        val prompt = text.trim()
        if (prompt.isEmpty() && blocks.isEmpty()) return
        // The agent is busy, or the message before is still waiting for it: this one waits its turn.
        if (outbox.enqueue(prompt, blocks, attachments)) return
        // A message that wasn't sent goes first, then the queue held back: every bubble shows, so the agent gets them all.
        var message: ExternalUnsent? = null
        _state.update { s -> s.sending(prompt, clock(), attachments) { key -> ExternalUnsent(listOfNotNull(key), prompt, blocks = blocks) }.let { (after, m) -> message = m; after } }
        persistSoon()
        outbox.save()
        events.sent(this)
        message?.let(::go)
    }

    /**
     * Changes queued message [id] to [text] before it goes; one that already went (or that the agent has, steered)
     * can't change any more, so [text] goes as a new message, as the normal chat does.
     */
    fun editQueued(id: String, text: String): Unit = if (outbox.edit(id, text)) Unit else send(text)

    /** Takes queued message [id] back, while it's still Locus's (not steered to the agent). */
    fun removeQueued(id: String) = outbox.drop { it.removed(id) }

    /** Drops every queued message that's still Locus's (the not-sent banner's Discard). */
    fun discardQueue() = outbox.drop { it.discarded() }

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
        if (move.keeps(message)) return
        outgoing = message
        if (_state.value.phase == ExternalPhase.Ready) {
            runPrompt(message.wire, message.blocks)
        } else {
            connectFor(message.wire, message.blocks)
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
    fun discardUnsent(): String? = outbox.discardUnsent()?.also { persistSoon() }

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
            scope.launch { reconnect.halt() }
        } else if (phase is ExternalPhase.Connecting || (_state.value.queued != null && phase !is ExternalPhase.Working)) {
            _state.update { it.queuedUnsent().holdQueue() }
            reconnect.control {
                shutdown()
                // Stopped before its program ran: there was no client whose end says so.
                _state.update { if (it.connecting && !it.reconnecting) it.copy(phase = ExternalPhase.Offline()) else it }
            }
            return
        }
        if (phase !is ExternalPhase.Working || phase.stopping) return
        turnLog.stopPressed()
        _state.update { it.copy(phase = phase.copy(stopping = true)) }
        cancelPermissions()
        val stopped = promptEnd ?: turnJob
        client?.let { c -> scope.launch { sessionId?.let { runCatching { c.cancel(it) } }; endStopped(c, stopped) } }
    }

    /** Stop was sent: an agent that doesn't end the turn in [stopGrace] is stopped. Over a connection that's down the time starts once it's back. */
    private suspend fun endStopped(c: AcpClient, stopped: Job? = promptEnd ?: turnJob) {
        c.transport.kept?.away?.first { !it }
        val ended = withTimeoutOrNull(stopGrace) { stopped?.join() }
        if (ended == null && stopped?.isActive == true) {
            // The agent didn't end the turn: stop its program.
            outbox.sendAfterStop = false
            shutdown()
            _state.update { it.copy(transcript = it.transcript.settle().notice(ExternalItem.Notice.Kind.STOPPED)) }
            persistNow()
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

    fun setMode(modeId: String) = inSession { c, id -> switches.mode(c, id, modeId) }

    /**
     * Sets the session's option [id] to [value] (a select's value id, or "true"/"false"). Shown at once; the
     * agent's answer then gives every option as it stands (a new model may have other effort levels), and a
     * refusal puts the option back.
     */
    fun setOption(id: String, value: String) = inSession { c, session -> switches.option(c, session, id, value) }

    private fun inSession(act: (AcpClient, String) -> Unit) = client?.let { c -> sessionId?.let { act(c, it) } } ?: Unit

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
        startEnded { connectJob }
        return client?.takeIf { _state.value.working || _state.value.phase == ExternalPhase.Ready } ?: throw AcpException(AcpException.INTERNAL_ERROR, "The agent isn't running.")
    }

    /** Stops a command the agent runs in a terminal (the tool row's Stop); the agent sees it end. */
    fun killTerminal(id: String) {
        scope.launch { runCatching { terminals.kill(id) } }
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

    /** "Continue on…": stops this chat's agent and keeps it stopped until the move is over. */
    internal val move = SessionMove(chatId, where, launcher, _state, saver, chunks, reconnect, kept, sends, stopGrace, ::stop, program = { client?.transport?.program }) {
        val starting = connectJob
        close()
        starting?.cancelAndJoin()
        // Cut off as it started, or while it waited for a sign-in: there's no client whose end says so.
        _state.update { (if (it.connecting) it.copy(phase = ExternalPhase.Offline()) else it).queuedUnsent().holdQueue() }
    }

    /** [close], then ends everything this session runs. */
    suspend fun dispose() {
        // First: a message whose files are still going would start the agent again.
        sends.stop()
        close()
        // A run left for the next start: there won't be one.
        kept.take()?.let { launcher.stopKept(chatId, it, where) }
        reconnect.busy.release()
        scope.cancel()
    }

    /**
     * Ends what's left of this session, its watchers, when the agent is stopped and everything the chat shows is in what's
     * stored: opened again, it is as it is now. Nothing is saved, as nothing changed. False when it has to stay.
     */
    internal fun release(): Boolean =
        (client == null && listOf(connectJob, turnJob).none { it?.isActive == true } && !move.active && !kept.pending && _state.value.stored && sends.leftOut.value.isEmpty()).also { if (it) scope.cancel() }

    private suspend fun start() = lock.withLock {
        val began = System.nanoTime()
        if (kept.pending && attach()) return@withLock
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
        val transport = runCatching { reconnect.stopLeft(); AcpTimings.time(chatId, "spawn") { spec.inLinux { launcher.launchFor(chatId, spec.launchCommand(where), where, scope) } } }.getOrElse { e ->
            if (e is CancellationException) throw e
            if (!(reconnect.active && worthRetry(e))) offline(launchProblem(e, where))
            return null
        }
        terminals.open()
        val c = connected(transport).also { it.start() }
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

    /** The client on [transport], the chat's from now on, its link watched and its end heard; not [AcpClient.start]ed yet. */
    private fun connected(transport: AcpTransport): AcpClient {
        val watch = (where as? ExternalWhere.Ssh)?.let { ExternalLinkWatch(transport, networkSwitches, _state.map { s -> s.working }, linkTimings) }
        val c = AcpClient(watch ?: transport, scope, Host(), files = files != null, terminalAuth = where is ExternalWhere.Phone, terminals = terminalStarter != null, elicitation = true, worded = switches::worded)
        client = c
        val link = transport.kept
        kept.link = link
        link?.save = { persistNow() }
        val watching = scope.launch { _state.follow(watch, link) }
        scope.launch {
            val end = c.connection.awaitEnd()
            watching.cancel()
            // A turn the agent answered before it ended is over first: it isn't cut.
            if (link != null) promptEnd?.join()
            if (client === c) ended(end, transport)
        }
        return c
    }

    /**
     * Goes on with the turn that runs on the machine since before Android ended Locus, or since Locus stopped trying to
     * reach it: working at once, the connection made meanwhile. False when it can't: the turn is cut, and the agent
     * starts as after any drop.
     */
    private suspend fun attach(): Boolean {
        closing = false
        val run = kept.run
        val transport = run?.let { launcher.attach(chatId, it, where, scope) }
        if (run == null || transport == null) {
            kept.take()?.let { launcher.stopKept(chatId, it, where) }
            reconnect.lostTurn(_state)
            return false
        }
        val c = connected(transport)
        kept.take()
        val answer = c.connection.requests.expect(run.turn)
        _state.update { it.goingOn(run, spec.id) }
        runTurn(c, ExternalUnsent(emptyList(), _state.value.cutOffOf(null).text), after = { reopen(c) }) { promptAnswer(answer) }
        c.start()
        if (run.stopping) scope.launch { endStopped(c) }
        return true
    }

    /**
     * The turn [attach] went on with ended: the session is opened again, for its options and modes, and the messages that
     * waited go. An agent that can't pick a session up goes on as it is.
     */
    private fun reopen(c: AcpClient) {
        if (client !== c || _state.value.phase != ExternalPhase.Ready) return
        val info = _state.value.agent
        if (info?.loadSession == true || info?.resumeSession == true) reconnect.control { shutdown(); connect(onOpen = true) } else sendWaiting()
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
    private fun reconnectAfter(end: AcpEnd?, transport: AcpTransport) = !closing && reconnect.dropped(end, transport, outgoing, turnJob)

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
        }?.let { switches.settle(c, it, previous, sessionTimeout) } ?: return
        sessionId = start.sessionId
        store.saveSession(chatId, start.sessionId)
        _state.update { switches.fit(it.copy(phase = ExternalPhase.Ready, modes = start.modes, options = start.options, earlier = false)) }
        switches.noted()
        persistNow()
        sendWaiting()
    }

    /**
     * The message that waited for the session, and the ones queued after it, as one prompt: its bubble is in the
     * transcript already, theirs join it. It waited because the user sent it (or Retry, or a sign-in that interrupted
     * it), so a queue held back meanwhile (the reconnect for the sign-in stopped the agent) goes with it. The start and
     * [afterStart] may both come for it: [takeWaiting] gives it to one, and what's sent meanwhile queues behind it.
     */
    private fun sendWaiting() {
        if (client == null) return
        val (prompt, blocks, joined) = _state.takeWaiting(clock) ?: return
        joined?.let { w -> outgoing = outgoing?.then(w) }
        outbox.save()
        runPrompt(prompt, blocks)
    }

    /**
     * Picks [previous] up again; null when the agent couldn't (a new session follows). With a transcript,
     * session/resume when the agent has it (nothing replayed), else session/load with its replay left out.
     * Without one (a session picked from the agent's list), session/load, whose replay becomes the transcript;
     * a message typed meanwhile (the one waiting to go) isn't a transcript and goes after the replay.
     * [announce]: a "Resumed" note marks it (a reconnect), not when the chat was just opened.
     */
    private suspend fun resume(c: AcpClient, info: AcpAgentInfo?, previous: String, announce: Boolean): AcpSessionStart? {
        val empty = outgoing?.keys.orEmpty().toSet().let { waiting -> _state.value.transcript.items.all { it.key in waiting } }
        // After a drop that cut a turn, session/load whenever the agent has it: its replay has what was missed.
        val wanted = empty || reconnect.pickUp
        val load = info.loads(wanted)
        replay.start(keep = wanted && load)
        if (empty && load) step(ExternalPhase.Connecting.Step.HISTORY)
        return try {
            val opened = runCatching { _state.openTold(info, brief) { told -> c.reopen(chatId, previous, where.cwd, load, sessionTimeout, told) } }
            // Not a new session in place of one the agent may still have: what that would lose is the user's.
            opened.exceptionOrNull()?.let { if (it is CancellationException || reconnect.keepsSession(it, empty)) throw it }
            opened.getOrNull()?.also { replay.resumed(empty, load, announce, reconnect) }
        } finally {
            replay.end()
        }
    }

    /** session/new; null when the agent needs a sign-in first (shown), including one that timed out while not signed in. */
    private suspend fun newSession(c: AcpClient, info: AcpAgentInfo?, previous: String?): AcpSessionStart? = try {
        _state.openTold(info, brief) { told -> c.newSession(where.cwd, sessionTimeout, told) }.also { if (previous != null) add(ExternalItem.Notice.Kind.NEW_SESSION) }
    } catch (e: AcpException) {
        val noModels = !spec.wantsSignIn(e, signedIn)
        if (noModels && !spec.noFreeModels(e, signedIn)) throw e
        signIn(info, if (noModels) ExternalPhase.SignIn.Why.NO_FREE_MODELS else ExternalPhase.SignIn.Why.AUTH_REQUIRED, stop = noModels)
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
            connectFor(failed.prompt, failed.blocks)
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
        _state.update { it.copy(phase = ExternalPhase.Working(clock()), transcript = it.transcript.saysKept(kept.link)) }
        val message = ExternalUnsent(emptyList(), text, blocks = blocks)
        runTurn(c, message) { undoNotes.prompt(chatId, c, id, message, _state.value.transcript, chunks::heard) }
    }

    /** Runs the turn [answer] waits for, asked by [message], and the queue after it; then [after]. The phase is Working already. */
    private fun runTurn(c: AcpClient, message: ExternalUnsent, after: () -> Unit = {}, answer: suspend () -> AcpStopReason) {
        outbox.sendAfterStop = false
        // Set before the turn's coroutine runs, so a Stop straight away waits for this prompt.
        val first = Job().also { promptEnd = it }
        val firstTurn = turnLog.start(_state.value)
        // Held before this returns (a reconnect lets its own hold go right after) and, ATOMIC, always let go at the end.
        onBusy(true)
        turnJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            try {
                // A turn that ends with messages queued goes straight on with them: still busy, no "finished" between.
                var next: ExternalUnsent? = turn(c, message, drained = false, firstTurn, first, answer)
                while (next != null) {
                    val queued: ExternalUnsent = next
                    next = turn(c, queued, drained = true, turnLog.start(_state.value)) { undoNotes.prompt(chatId, c, sessionId.orEmpty(), queued, _state.value.transcript, chunks::heard) }
                }
            } finally {
                onBusy(false)
                withContext(NonCancellable) { persistNow() }
            }
            after()
        }
    }

    /**
     * One turn, asked by [message] and over when [answer] returns ([drained]: the queue, sent after the turn before);
     * returns what goes next (the queue, after end_turn or a Stop & send), or null.
     */
    private suspend fun turn(c: AcpClient, message: ExternalUnsent, drained: Boolean, turn: Long, end: CompletableJob = Job(), answer: suspend () -> AcpStopReason): ExternalUnsent? {
        promptEnd = end
        // How the turn ended, for its receipt: cut off (the session was disposed) unless something below says otherwise.
        var outcome: Pair<dev.locus.core.model.TaskOutcome, String?> = dev.locus.core.model.TaskOutcome.INTERRUPTED to null
        try {
            // The turn's last chunks show before it ends.
            val stop = answer().also { chunks.flush() }
            _state.update { it.copy(transcript = it.transcript.told(sessionId)) }
            outcome = ExternalTurnLog.outcomeOf(stop) to null
            // Settled, with its notice; the queue goes next ([ExternalOutbox.turnEnded]), or null.
            outgoing = null
            return outbox.turnEnded(stop, current = client === c).also { outgoing = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AcpClosedException) {
            // Parked: not over, the agent may still work on it, and the next start attaches ([ended]).
            val parked = c.transport.kept?.parked != null
            // The connection's end is reported by its watcher; a Stop that had to end the program is still a Stop.
            if (!parked) outcome = turnLog.closed(turn)
            // Queued messages the agent died before answering at all didn't reach it, as far as anyone can tell: Not sent. After a
            // drop over SSH nobody can tell ([ExternalReconnect]), and the foreground service is held from here.
            if (!parked && !reconnect.cutBy(e.end) && drained) _state.update { it.unanswered(message) }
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
            outbox.change { it.failedWith(ExternalFailure(ExternalFailure.readable(e.message.orEmpty()), text, blocks, limit = AgentLimitErrors.isLimit(e))) }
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
        val c = client?.takeIf { _state.value.agent?.setTitle == true } ?: return null
        return sessionId?.let { id -> titleNotes.push(title) { c.setTitle(id, title, sessionTimeout) } }
    }

    /** Runs [block] for as long as this session lives (until [dispose]). */
    fun launchWhileOpen(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)

    private suspend fun ended(end: AcpEnd?, transport: AcpTransport) {
        client = null
        val parked = transport.kept?.parked
        if (parked != null) kept.park(transport.kept!!) else kept.link = null
        cancelPermissions()
        scope.launch { terminals.close() }
        // An attempt to reconnect sees its own connection's end; a drop reconnects by itself.
        if (parked != null) {
            _state.update { it.copy(phase = ExternalPhase.Offline(parked)).holdQueue() }
        } else if (reconnect.active || reconnectAfter(end, transport)) {
            return
        } else if (closing || end == AcpEnd.Stopped) {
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
        kept.link = null
        cancelPermissions()
        turnJob?.cancel()
        withContext(NonCancellable) { terminals.close() }
        withContext(NonCancellable) { runCatching { c.stop() } }
        _state.update { it.copy(phase = ExternalPhase.Offline(), transcript = it.transcript.settle()).holdQueue() }
        outbox.save()
    }

    private fun cancelPermissions() {
        permissionDesk.cancelAll()
        // The agent's questions end with the turn the same way: answered "cancel".
        questionDesk.cancelAll()
    }

    private fun add(kind: ExternalItem.Notice.Kind) = _state.update { it.copy(transcript = it.transcript.noted(kind)) }

    private fun persistSoon() = saver.soon()

    private suspend fun persistNow() = saver.now()

    private inner class Host : AcpClientHost {
        override fun onUpdate(sessionId: String, update: AcpUpdate) {
            // Kiro read a steered message (into the transcript), or the turn ended first (it waits with the queue).
            if (update is AcpUpdate.Steering) return outbox.kiro(update)
            // The agent's name for the session counts however it comes, replayed or live: it's what the agent lists.
            if (update is AcpUpdate.Title) events.titled(this@ExternalAgentSession, update.title)
            // A replayed session's old usage says nothing about the plan now.
            if (!replay.running) QuotaSignal.of(update)?.let(onQuota)
            // The bytes of a file or picture go to a file first; the transcript keeps its path. Not those of a replay
            // Locus already has the transcript of.
            val saved = if (replay.keeps || !update.shown) update.savedBy(media, chatId) else update
            if (!replay.takes(saved)) applyUpdate(saved)
        }

        override fun onNotification(method: String, params: kotlinx.serialization.json.JsonObject) {
            if (method == KIRO_METADATA) QuotaParsers.kiroMetering(params)?.let { onQuota(QuotaSignal.Credits(it)) }
            // A sign-out while the chat is idle shows the sign-in now; in one step, so updates apply in order and a message sent meanwhile isn't covered.
            if (method == AUTH_STATUS_UPDATE) _state.update { it.signedOut(AcpAuthStatus.parse(params), spec, where) }
            if (method == ELICITATION_COMPLETE) (params["elicitationId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let(questionDesk::complete)
        }

        override suspend fun elicit(request: AcpElicitation): AcpElicitAnswer = questionDesk.ask(request)

        private fun applyUpdate(update: AcpUpdate) {
            // More of the message being written waits to be joined: not a transcript copy and a state change per chunk.
            if (chunks.held(update)) return
            switches.take(update, client, sessionId)
            if (update is AcpUpdate.ToolCall || update is AcpUpdate.ToolCallUpdate || update is AcpUpdate.AgentFile) persistSoon()
        }

        override suspend fun requestPermission(request: AcpPermissionRequest): String? = permissionDesk.ask(request)

        override suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?): String = fileDesk.read(path, line, limit)

        override suspend fun writeTextFile(sessionId: String, path: String, content: String) = fileDesk.write(path, content, _state.value.transcript.turnKey)

        override suspend fun createTerminal(sessionId: String, request: AcpTerminalRequest): String = terminals.forCall("terminal/create").create(request)

        override suspend fun terminalOutput(sessionId: String, terminalId: String): AcpTerminalOutput = terminals.forCall("terminal/output").output(terminalId)

        override suspend fun waitForTerminalExit(sessionId: String, terminalId: String): AcpTerminalExit =
            terminals.forCall("terminal/wait_for_exit").waitForExit(terminalId)

        override suspend fun killTerminal(sessionId: String, terminalId: String) = terminals.forCall("terminal/kill").kill(terminalId)

        override suspend fun releaseTerminal(sessionId: String, terminalId: String) = terminals.release(terminalId)
    }

    companion object {
        /** Locus's own option ids, for the question it asks before a write to the agent's settings. */
        const val ALLOW = "locus-allow"
        const val REJECT = "locus-reject"

        /** What an agent's end means for the user. */
        fun problemOf(end: AcpEnd?, stderr: String): ExternalProblem = agentProblemOf(end, stderr)
    }
}

/** Kiro's own notification with the turn's context use and the credits it cost (kiro.dev/docs/cli/acp). */
private const val KIRO_METADATA = "_kiro.dev/metadata"

/** The agent's word that a link opened from a question is done (protocol/v1/elicitation, "URL completion"). */
private const val ELICITATION_COMPLETE = "elicitation/complete"

/** How long [startEnded] waits: past a start's own time limits. */
private val START_WAIT = 3.minutes

/**
 * Waits for the start [running] now, and one that takes its place (a reconnect). Then the phase says how it went; before
 * it runs, the phase is still the last end's. Stopped, refused by a move or failed, there's none left to wait for.
 */
private suspend fun startEnded(running: () -> Job?) {
    withTimeoutOrNull(START_WAIT) {
        var start = running()
        while (start != null) {
            start.join()
            start = running().takeIf { it?.isActive == true }
        }
    }
}

/** While the connection is there: its [watch] runs, and the chat says when the agent goes on without it ([link]). */
private suspend fun MutableStateFlow<ExternalChatState>.follow(watch: ExternalLinkWatch?, link: KeptLink?) = coroutineScope {
    launch { watch?.run() }
    link?.away?.collect { away -> update { it.copy(away = away) } }
}

/** This transcript with the note that the agent works on without the phone, once in a chat ([link]: it does). */
private fun ExternalTranscript.saysKept(link: KeptLink?): ExternalTranscript =
    if (link == null || items.any { it is ExternalItem.Notice && it.kind == ExternalItem.Notice.Kind.KEPT }) this else notice(ExternalItem.Notice.Kind.KEPT, link.limit.inWholeHours.toString())

/** A chat as it opens, with its saved [transcript] and [queue]. */
private fun openedWith(transcript: ExternalTranscript, queue: List<ExternalQueued>, hasSession: Boolean) = ExternalChatState(
    transcript = transcript,
    // A message left not sent last time is still not sent (its bubbles are marked in the saved transcript).
    unsent = ExternalUnsent.of(transcript),
    // A session picked from the agent's list has an id and no transcript yet: its earlier messages are still to come.
    earlier = hasSession && transcript.items.isEmpty(),
    queue = queue,
    queueHeld = queue.isNotEmpty(),
)

/**
 * session/prompt with [message], after what the session [id] hasn't been told: the note its chat goes on from ([transcript])
 * and the files the user undid. Those wait again when it fails, unless the agent had started on it ([heard] went up) or
 * works on without the connection.
 */
private suspend fun UndoNotes.prompt(chatId: String, c: AcpClient, id: String, message: ExternalUnsent, transcript: ExternalTranscript, heard: () -> Int): AcpStopReason {
    val before = heard()
    return telling(chatId, reached = { it.isSuccess || heard() != before || c.transport.kept?.parked != null }) { undone -> c.send(id, message.after(undone).after(transcript.untold(id))) }
}

/** This message after [note], when there is one the session hasn't been given. */
private fun ExternalUnsent.after(note: String?): ExternalUnsent = if (note == null) this else copy(preface = listOfNotNull(note, preface).joinToString("\n\n"))

/** session/prompt with [message]. Text first (every agent takes it), then files and pictures. */
private suspend fun AcpClient.send(id: String, message: ExternalUnsent): AcpStopReason =
    prompt(id, listOfNotNull(message.wire.takeIf { it.isNotEmpty() }?.let { AcpPromptBlock.Text(it) }) + message.blocks)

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
