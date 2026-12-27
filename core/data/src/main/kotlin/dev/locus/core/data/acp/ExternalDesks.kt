package dev.locus.core.data.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/** The terminals of the running agent of one chat ([ExternalTerminals], a new set with each start) as the chat shows them; [starter] null: none are offered. */
internal class ExternalTerminalDesk(
    private val state: MutableStateFlow<ExternalChatState>,
    private val scope: CoroutineScope,
    private val starter: TerminalStarter?,
    private val cwd: String,
    private val blockReason: suspend (String) -> String?,
    private val saveSoon: () -> Unit,
) {
    @Volatile private var running: ExternalTerminals? = null

    /** An agent starts: its terminals are its own. */
    fun open() {
        running = starter?.let { ExternalTerminals(scope, it, cwd, blockReason, onChange = ::changed) }
    }

    /** The terminals, for the agent's call of [method]; refused when there are none. */
    fun forCall(method: String): ExternalTerminals = running ?: throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: $method")

    suspend fun kill(id: String) {
        running?.kill(id)
    }

    /** terminal/release: how it ended stays in its tool call. */
    suspend fun release(id: String) {
        val ended = forCall("terminal/release").release(id) ?: return
        state.update { s -> s.copy(transcript = s.transcript.withTerminal(ended), terminals = s.terminals - id) }
        saveSoon()
    }

    /** Stops every terminal command and keeps how each ended in its tool call. */
    suspend fun close() {
        val open = running ?: return
        running = null
        open.closeAll().takeIf { it.isNotEmpty() }?.let { ended -> state.update { it.withEnded(ended) } }
    }

    /** A terminal's output or end, live in the chat. */
    private fun changed(view: ExternalTerminalView) {
        // Once it has ended, its output is kept in the tool call too, so a restart still shows it.
        state.update { s -> s.copy(terminals = s.terminals + (view.id to view), transcript = if (view.running) s.transcript else s.transcript.withTerminal(view)) }
        if (!view.running) saveSoon()
    }
}

/** The project's files for the agent of chat [chatId] in [cwd]; [files] null: none are offered. A write to a file that steers the agent asks first. */
internal class ExternalFileDesk(private val chatId: String, private val cwd: String, private val files: ExternalFiles?, private val permissions: ExternalPermissionDesk) {
    private val writes = AtomicLong(0)

    suspend fun read(path: String, line: Int?, limit: Int?): String = offered("fs/read_text_file").read(chatId, cwd, path, line, limit)

    /** Writes [content] to [path] as a change of turn [turnKey]. */
    suspend fun write(path: String, content: String, turnKey: String?) {
        val f = offered("fs/write_text_file")
        if (f.asksFirst(cwd, path) && !permissions.allowsWrite("locus-write-${writes.incrementAndGet()}", path, content)) {
            throw AcpException(AcpException.INTERNAL_ERROR, "The user didn't allow writing $path.")
        }
        f.write(chatId, cwd, path, content, turnKey ?: "agent", "acp-write-${writes.incrementAndGet()}")
    }

    private fun offered(method: String) = files ?: throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: $method")
}

/**
 * session/load replays the history as updates: Locus already has it, so they're not shown twice. A session
 * opened from the agent's list has no transcript in Locus yet: its replay is the transcript, built apart
 * ([ExternalReplay]) and shown once when the load ends (one state change and one save, however long the history).
 */
internal class ExternalReplayDesk(private val chatId: String, private val state: MutableStateFlow<ExternalChatState>) {
    /** A session/load or session/resume runs. */
    @Volatile var running = false
        private set
    @Volatile private var history: ExternalReplay? = null

    /** Updates replayed so far, for the timing line. */
    @Volatile private var updates = 0
    private var began = 0L

    /** A load starts; [keep]: its replay is built into a transcript. */
    fun start(keep: Boolean) {
        updates = 0
        running = true
        if (keep) history = ExternalReplay()
        began = System.nanoTime()
    }

    /** What comes now is new to Locus: live, or a replay that becomes a transcript. */
    val keeps: Boolean get() = !running || history != null

    /** Whether [update] belongs to the replay (built in, or left out since Locus has it) rather than to the chat. */
    fun takes(update: AcpUpdate): Boolean {
        if (running) updates++
        if (!update.shown) return false
        history?.add(update)
        return running
    }

    private fun result(): ExternalTranscript? = history?.result()

    /** The session was picked up: a note when that's news ([announce]), or the replayed history as the transcript. */
    fun resumed(empty: Boolean, load: Boolean, announce: Boolean, reconnect: ExternalReconnect) {
        when {
            // What the cut turn did while the connection was down, merged in; never shown as the replay comes.
            !empty && reconnect.pickUp -> result()?.takeIf { load }.let { missed -> state.update { it.copy(transcript = reconnect.pickedUp(it.transcript, missed)) } }
            !empty -> if (announce) note(ExternalItem.Notice.Kind.RESUMED)
            // A session picked from the agent's list that it can't replay: say its messages aren't shown.
            !load -> note(ExternalItem.Notice.Kind.RESUMED_WITHOUT_HISTORY)
            else -> show()
        }
    }

    private fun note(kind: ExternalItem.Notice.Kind) = state.update { it.copy(transcript = it.transcript.noted(kind)) }

    /** The replayed history becomes the transcript, in one change; a message typed while it loaded follows it. */
    private fun show() {
        val replay = result()?.settle() ?: return
        state.update { s -> s.copy(transcript = replay.thenWaiting(s.transcript).copy(mode = s.transcript.mode)) }
    }

    /** The replay is over (shown, skipped, or failed): its timing line, and the chat no longer waits for earlier messages. */
    fun end() {
        val items = result()?.items?.size
        running = false
        history = null
        state.update { it.copy(earlier = false) }
        val detail = "updates=$updates" + (items?.let { " items=$it" } ?: " skipped")
        AcpTimings.log(chatId, "replay", (System.nanoTime() - began) / AcpTimings.NANOS_PER_MS, detail)
    }
}
