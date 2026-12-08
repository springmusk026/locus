package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.LocalFileRefs
import dev.locus.core.data.repository.TrackedChange

/**
 * One row of an external-agent chat, in the normal chat's shapes (docs/design/external-agents.md, "The
 * chat"): the user's bubble, the agent's reply, a steps card for a run of tool calls with the narration
 * between them, a thought, a notice, the turn's changes, and the working line.
 */
internal sealed interface ExternalRow {
    val key: String

    data class User(val item: ExternalItem.User) : ExternalRow {
        override val key: String get() = item.key
    }

    /**
     * The agent's reply: its text with the local files it names taken out ([LocalFileRefs]), shown as
     * file cards under it with the files it sent ([ExternalItem.Agent.files]).
     */
    data class Reply(val item: ExternalItem.Agent, val text: String, val refs: List<LocalFileRefs.Ref>, val streaming: Boolean) : ExternalRow {
        override val key: String get() = item.key
    }

    /** A thought on its own (the agent thought, then answered without a tool call). */
    data class Thought(val item: ExternalItem.Thought) : ExternalRow {
        override val key: String get() = item.key
    }

    /** A run of tool calls, with the agent's narration ([ExternalItem.Agent]) and thoughts between them. */
    data class Steps(val steps: List<ExternalItem>) : ExternalRow {
        override val key: String get() = "steps:" + steps.first().key
        val calls: List<ExternalItem.Tool> get() = steps.filterIsInstance<ExternalItem.Tool>()
    }

    data class Notice(val item: ExternalItem.Notice) : ExternalRow {
        override val key: String get() = item.key
    }

    data class Changes(val turn: String, val files: List<TrackedChange>) : ExternalRow {
        override val key: String get() = "$turn:changes"
    }

    /** The turn runs but nothing in it moves: no reply being written, no tool running. */
    data object Working : ExternalRow {
        override val key: String get() = "working"
    }

    /** A tool call runs: its title on the live line under the steps, as Locus's own chat says what it's doing. */
    data class Live(val title: String) : ExternalRow {
        override val key: String get() = "live"
    }
}

/**
 * [state]'s transcript as rows. Within a turn, everything up to its last tool call is the turn's work: tool
 * calls, the agent's narration between them and its thoughts share one steps card, as Locus's own steps
 * do. What comes after the last tool call is the reply. A reply that carries files stays a reply wherever
 * it is, so its cards show. The turn's changes close it once the next turn starts or it ends.
 */
internal fun externalRows(state: ExternalChatState, changed: Map<String, List<TrackedChange>>): List<ExternalRow> {
    val items = state.transcript.items
    val lastTool = lastToolIndex(items)
    val rows = RowBuilder(changed)
    items.forEachIndexed { i, item -> rows.add(item, inWork = lastTool[i] > i, streaming = state.working && i == items.lastIndex) }
    rows.closeTurn()
    return rows.rows + listOfNotNull(liveRow(state))
}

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

/** The line under everything while the agent works: the running tool's title, or the working line when nothing moves. */
private fun liveRow(state: ExternalChatState): ExternalRow? {
    val items = state.transcript.items
    val running = items.lastOrNull { it is ExternalItem.Tool && it.call.status.running } as ExternalItem.Tool?
    return when {
        !state.working -> null
        running != null -> ExternalRow.Live(running.call.title)
        items.lastOrNull() !is ExternalItem.Agent -> ExternalRow.Working
        else -> null
    }
}

/** Gathers the rows: a run of work goes into one steps card, a turn ends with its changes. */
private class RowBuilder(private val changed: Map<String, List<TrackedChange>>) {
    val rows = ArrayList<ExternalRow>()
    private val run = mutableListOf<ExternalItem>()
    private var turn: String? = null

    fun add(item: ExternalItem, inWork: Boolean, streaming: Boolean) {
        when (item) {
            is ExternalItem.User -> {
                closeTurn()
                turn = item.key
                rows += ExternalRow.User(item)
            }
            is ExternalItem.Tool -> run += item
            is ExternalItem.Thought -> if (inWork) run += item else row(ExternalRow.Thought(item))
            is ExternalItem.Agent -> agent(item, inWork, streaming)
            is ExternalItem.Notice -> row(ExternalRow.Notice(item))
        }
    }

    /** Narration within the work is a step; a reply, or narration that carries files, is a row of its own. */
    private fun agent(item: ExternalItem.Agent, inWork: Boolean, streaming: Boolean) {
        val extracted = LocalFileRefs.extract(item.text)
        if (inWork && item.files.isEmpty() && extracted.refs.isEmpty()) {
            if (item.text.isNotBlank()) run += item
        } else {
            row(ExternalRow.Reply(item, extracted.text, extracted.refs, streaming))
        }
    }

    private fun row(row: ExternalRow) {
        flush()
        rows += row
    }

    private fun flush() {
        if (run.isNotEmpty()) rows += ExternalRow.Steps(run.toList())
        run.clear()
    }

    fun closeTurn() {
        flush()
        turn?.let { t -> changed[t]?.takeIf { it.isNotEmpty() }?.let { rows += ExternalRow.Changes(t, it) } }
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
