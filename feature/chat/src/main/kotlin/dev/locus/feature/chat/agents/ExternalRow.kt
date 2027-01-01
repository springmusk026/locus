package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AgentTurnRecord
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalFailure
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalQueued
import dev.locus.core.data.acp.LocalFileRefs
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.model.CheckEnd
import dev.locus.core.model.checkEnds

/**
 * One row of an external-agent chat, in the normal chat's shapes (docs/design/external-agents.md, "The
 * chat"): the user's bubble, the agent's reply, a steps card for a run of tool calls with the narration
 * between them, a thought, a notice, the turn's changes, and the working line.
 */
internal sealed interface ExternalRow {
    val key: String

    /** The user's message; [notSent]: it never reached the agent ([ExternalChatState.unsent]). */
    data class User(val item: ExternalItem.User, val notSent: Boolean = false) : ExternalRow {
        override val key: String get() = item.key
    }

    /**
     * The agent's reply: its text with the local files it names taken out ([LocalFileRefs]), shown as
     * file cards under it with the files it sent ([ExternalItem.Agent.files]). While it [streaming], its text is
     * left as the agent writes it (taking a file out would rewrite text already shown), and the screen reads it
     * from the live stream rather than from here. [outside]: written after the agent read outside content (the
     * web, a command's output), so its links follow the normal chat's rules for those ([LinkContext]).
     * [changed]: the workspace paths the agent changed in this turn (still standing), so its file list can
     * tell a file it changed from one it only named. [listed]: those of them whose lines the turn's changes show.
     */
    data class Reply(
        val item: ExternalItem.Agent,
        val text: String,
        val refs: List<LocalFileRefs.Ref>,
        val streaming: Boolean,
        val outside: Boolean = true,
        val changed: Set<String> = emptySet(),
        val listed: Set<String> = emptySet(),
    ) : ExternalRow {
        override val key: String get() = item.key
    }

    /** A thought on its own (the agent thought, then answered without a tool call). */
    data class Thought(val item: ExternalItem.Thought) : ExternalRow {
        override val key: String get() = item.key
    }

    /** A run of tool calls, with the agent's short narration ([ExternalItem.Agent]) and thoughts between them. */
    data class Steps(val steps: List<ExternalItem>, val working: Boolean = false, val outside: Boolean = true) : ExternalRow {
        override val key: String get() = "steps:" + steps.first().key
        val calls: List<ExternalItem.Tool> get() = steps.filterIsInstance<ExternalItem.Tool>()
    }

    data class Notice(val item: ExternalItem.Notice) : ExternalRow {
        override val key: String get() = item.key
    }

    /** Where the chat went on, or goes on from ("Continue on…"). */
    data class Handoff(val item: ExternalItem.Handoff) : ExternalRow {
        override val key: String get() = item.key
    }

    /** The files the turn changed; [result]: how it went, once it ended, which heads them (docs/design/task-receipt.md). */
    data class Changes(val turn: String, val files: List<TrackedChange>, val result: Receipt? = null) : ExternalRow {
        override val key: String get() = "$turn:changes"
    }

    /**
     * How a turn that changed no files went, once it ended (docs/design/external-agents.md, "After a turn"): its
     * [record] has the outcome, the time and the cost the agent reported. [current]: the chat's latest turn. [checks]: the
     * tests, builds and checks its steps show ([agentChecks]).
     */
    data class Receipt(val turn: String, val record: AgentTurnRecord, val current: Boolean = true, val checks: List<CheckEnd> = emptyList()) : ExternalRow {
        override val key: String get() = "$turn:receipt"
    }

    /** The turn runs but nothing in it moves: no reply being written, no tool running. */
    data object Working : ExternalRow {
        override val key: String get() = "working"
    }

    /** The agent asked something or wants a permission: nothing moves while it waits for the user. */
    data object Waiting : ExternalRow {
        override val key: String get() = "waiting"
    }

    /** A tool call runs: its title on the live line under the steps, as Locus's own chat says what it's doing. */
    data class Live(val title: String) : ExternalRow {
        override val key: String get() = "live"
    }

    /**
     * A message waiting to go ([ExternalChatState.queue]), [position] of [total]: when it goes ([wait]), and what its
     * Send now does ([sendNow], null where there's none: no turn running, or the agent has it already).
     */
    data class Queued(val item: ExternalQueued, val position: Int, val total: Int, val wait: QueuedWait, val sendNow: QueuedSendNow?) : ExternalRow {
        override val key: String get() = "queued:" + item.id
    }
}

/** When a queued message goes, as its label says. */
internal enum class QueuedWait {
    /** When the agent's turn ends. */
    TURN,

    /** When the agent is ready (it's starting, or the message before waits for it). */
    START,

    /** The agent has it and reads it after its current step (steered). */
    STEERED,

    /** Not sent: held back until the user sends it. */
    HELD,
}

/** What a queued message's Send now does. */
internal enum class QueuedSendNow {
    /** Joins the running turn (steering). */
    STEER,

    /** Stops the turn, then sends the queue. */
    STOP_AND_SEND,
}

/** Whether this row shows the transcript item [key] (a search result, say). */
internal fun ExternalRow.shows(key: String): Boolean = when (this) {
    is ExternalRow.Steps -> steps.any { it.key == key }
    else -> this.key == key
}

/**
 * [state]'s transcript as rows. Within a turn, everything up to its last tool call is the turn's work: tool
 * calls, the agent's short narration between them and its thoughts share one steps card, as Locus's own steps
 * do. What comes after the last tool call is the reply. Narration longer than a short note ([isNote]), and a
 * reply that carries files, stays a reply wherever it is, so it's read in full and its cards show. The turn's
 * changes close it once the next turn starts or it ends. An error the banner says isn't a row too ([saidByBanner]).
 */
internal fun externalRows(
    state: ExternalChatState,
    changed: Map<String, List<TrackedChange>>,
    receipts: Map<String, AgentTurnRecord> = emptyMap(),
): List<ExternalRow> {
    val items = state.transcript.items.let { all -> if (saidByBanner(all.lastOrNull(), state.failed)) all.dropLast(1) else all }
    val lastTool = lastToolIndex(items)
    // An agent out of reach may still be at its tools: they aren't said not to have run.
    val going = state.working || (state.phase as? ExternalPhase.Offline)?.problem is ExternalProblem.SshAway
    val rows = RowBuilder(changed, receipts, going, state.unsent?.keys.orEmpty(), items.lastOrNull { it is ExternalItem.User }?.key)
    items.forEachIndexed { i, item -> rows.add(item, inWork = lastTool[i] > i, streaming = state.working && i == items.lastIndex) }
    rows.closeTurn()
    return rows.rows + listOfNotNull(liveRow(state)) + queuedRows(state)
}

/** The transcript's line for the error the banner over the composer shows with its buttons: it comes back once the banner is closed. */
private fun saidByBanner(last: ExternalItem?, failed: ExternalFailure?): Boolean =
    failed != null && last is ExternalItem.Notice && last.kind == ExternalItem.Notice.Kind.FAILED && last.detail.orEmpty() == failed.message

/** The queue's messages after everything else, in order, as pending bubbles. */
internal fun queuedRows(state: ExternalChatState): List<ExternalRow.Queued> {
    val stopping = (state.phase as? ExternalPhase.Working)?.stopping == true
    return state.queue.mapIndexed { i, q ->
        val local = q.steer == ExternalQueued.Steer.LOCAL
        val wait = when {
            !local -> QueuedWait.STEERED
            state.queueHeld -> QueuedWait.HELD
            state.working -> QueuedWait.TURN
            else -> QueuedWait.START
        }
        val now = when {
            !state.working || !local || stopping -> null
            state.steers(q) -> QueuedSendNow.STEER
            else -> QueuedSendNow.STOP_AND_SEND
        }
        ExternalRow.Queued(q, i + 1, state.queue.size, wait, now)
    }
}

/**
 * Narration short enough to read as a step: one paragraph of at most [NOTE_CHARS] characters with no headings,
 * lists, tables, quotes or code blocks. Anything longer is the agent explaining, and shows as a reply.
 */
internal fun isNote(text: String): Boolean {
    val t = text.trim()
    return t.length <= NOTE_CHARS && "\n\n" !in t && t.lineSequence().none { BLOCK.containsMatchIn(it) }
}

private const val NOTE_CHARS = 280

/** A Markdown line that starts a block: a heading, list item, quote, table row or fence. */
private val BLOCK = Regex("""^\s*(#{1,6}\s|[-*+]\s|\d+[.)]\s|>|\||```|~~~)""")

/** Tools whose results bring outside content in (the web, a command's output, a tool Locus doesn't know), as Locus's own taint counts them. */
private val AcpToolKind.readsOutside: Boolean
    get() = this == AcpToolKind.FETCH || this == AcpToolKind.EXECUTE || this == AcpToolKind.OTHER

/** For each item, the index of its turn's last tool call (-1 when none): narration before it is a step. */
private fun lastToolIndex(items: List<ExternalItem>): IntArray {
    val lastTool = IntArray(items.size) { -1 }
    var latest = -1
    for (i in items.indices.reversed()) {
        val item = items[i]
        if (item is ExternalItem.User) latest = -1 else if (item is ExternalItem.Tool && latest == -1) latest = i
        lastTool[i] = latest
    }
    return lastTool
}

/** The agent can't go on until the user answers a card above the composer. */
private val ExternalChatState.waitsForUser: Boolean get() = permissions.isNotEmpty() || questions.isNotEmpty()

/** The line under everything while the agent works: the running tool's title, or the working line when nothing moves. */
private fun liveRow(state: ExternalChatState): ExternalRow? {
    val items = state.transcript.items
    val running = items.lastOrNull { it is ExternalItem.Tool && it.call.status.running } as ExternalItem.Tool?
    return when {
        !state.working -> null
        state.waitsForUser -> ExternalRow.Waiting
        running != null -> ExternalRow.Live(running.call.title)
        items.lastOrNull() !is ExternalItem.Agent -> ExternalRow.Working
        else -> null
    }
}

/** Gathers the rows: a run of work goes into one steps card, a turn ends with its changes. */
private class RowBuilder(
    private val changed: Map<String, List<TrackedChange>>,
    private val receipts: Map<String, AgentTurnRecord>,
    private val working: Boolean,
    private val unsent: List<String>,
    private val lastTurn: String?,
) {
    val rows = ArrayList<ExternalRow>()
    private val run = mutableListOf<ExternalItem>()
    private var turn: String? = null

    /** Every tool call of the turn, for what it tested. */
    private val calls = mutableListOf<AcpToolCall>()

    /** The agent has read outside content by this point in the chat. */
    private var outside = false

    fun add(item: ExternalItem, inWork: Boolean, streaming: Boolean) {
        when (item) {
            is ExternalItem.User -> {
                closeTurn()
                turn = item.key
                rows += ExternalRow.User(item, notSent = item.key in unsent)
            }
            is ExternalItem.Tool -> {
                run += item
                calls += item.call
                if (item.call.kind.readsOutside) outside = true
            }
            is ExternalItem.Thought -> if (inWork) run += item else row(ExternalRow.Thought(item))
            is ExternalItem.Agent -> agent(item, inWork, streaming)
            is ExternalItem.Notice -> row(ExternalRow.Notice(item))
            is ExternalItem.Handoff -> row(ExternalRow.Handoff(item))
        }
    }

    /**
     * Short narration within the work is a step; a reply, long narration, or narration that carries files is a row
     * of its own. A reply being written isn't searched for files: that waits until it's done.
     */
    private fun agent(item: ExternalItem.Agent, inWork: Boolean, streaming: Boolean) {
        val extracted = if (streaming) LocalFileRefs.Extracted(item.text, emptyList()) else LocalFileRefs.extract(item.text)
        val plainNote = item.files.isEmpty() && extracted.refs.isEmpty() && isNote(item.text)
        if (inWork && plainNote) {
            if (item.text.isNotBlank()) run += item
        } else if (streaming || item.text.isNotBlank() || item.files.isNotEmpty()) {
            val standing = standing()
            row(ExternalRow.Reply(item, extracted.text, extracted.refs, streaming, outside, standing.paths(), standing.filterNot { it.binary }.paths()))
        }
    }

    /** What this turn changed and still stands; deleted files aren't there to open. */
    private fun standing(): List<TrackedChange> = turn?.let { changed[it] }.orEmpty().filter { !it.undone && it.kind != TrackedChange.Kind.DELETED }

    private fun List<TrackedChange>.paths(): Set<String> = mapTo(HashSet()) { it.path }

    private fun row(row: ExternalRow) {
        flush()
        rows += row
    }

    private fun flush() {
        if (run.isNotEmpty()) rows += ExternalRow.Steps(run.toList(), working, outside)
        run.clear()
    }

    fun closeTurn() {
        flush()
        val checks = checkEnds(agentChecks(calls))
        calls.clear()
        val t = turn ?: return
        val files = changed[t].orEmpty()
        // A turn's receipt once it ended; a turn still running (or sent again, running anew) has none yet.
        val receipt = receipts[t]?.takeIf { it.endedAt != null && it.outcome != null }?.let { ExternalRow.Receipt(t, it, current = t == lastTurn, checks) }
        if (files.isNotEmpty()) rows += ExternalRow.Changes(t, files, receipt) else if (receipt != null) rows += receipt
    }
}

internal val AcpToolStatus.running: Boolean get() = this == AcpToolStatus.PENDING || this == AcpToolStatus.IN_PROGRESS

/** The Locus tool whose colour and icon fit an ACP tool kind. */
internal fun AcpToolKind.toolName(): String = when (this) {
    AcpToolKind.READ -> "read_file"
    AcpToolKind.EDIT -> "edit_file"
    AcpToolKind.DELETE -> "delete_file"
    AcpToolKind.MOVE -> "move_file"
    AcpToolKind.SEARCH -> "search_files"
    AcpToolKind.EXECUTE -> "run_command"
    AcpToolKind.FETCH -> "web_read"
    AcpToolKind.THINK, AcpToolKind.SWITCH_MODE, AcpToolKind.OTHER -> ""
}

/**
 * The project files a message names the way the `@` list puts them in (`` `src/a.kt` ``), in order, once
 * each. Which of them are files is for the caller to check.
 */
internal fun mentionedPaths(text: String): List<String> =
    MENTION.findAll(text).map { (it.groupValues[1].ifEmpty { it.groupValues[2] }).trim() }
        .filter { it.isNotEmpty() && '\n' !in it && !it.startsWith("/") && ".." !in it.split('/') }
        .distinct().toList()

/** `` `path` `` or, for a path with a backtick, ``` `` path `` ``` (MentionQuery.quoted). */
private val MENTION = Regex("``\\s(.+?)\\s``|`([^`\\s][^`]*)`")
