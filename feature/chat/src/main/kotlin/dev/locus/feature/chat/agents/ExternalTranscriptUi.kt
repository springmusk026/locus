package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UserBubbleShape
import dev.locus.feature.chat.AssistantMarkdown
import dev.locus.feature.chat.ChangeActions
import dev.locus.feature.chat.ChangesCard
import dev.locus.feature.chat.ChatItem
import dev.locus.feature.chat.R
import dev.locus.feature.chat.StreamingAssistantMarkdown
import dev.locus.feature.chat.ThoughtRow

/** One row of the transcript, with the turn's changes card after its last item. */
private sealed interface Line {
    val key: String

    data class Item(val item: ExternalItem, val streaming: Boolean) : Line {
        override val key: String get() = item.key
    }

    data class Changes(val turn: String, val files: List<TrackedChange>) : Line {
        override val key: String get() = "$turn:changes"
    }

    /** The turn runs but nothing in it moves: no reply being written, no tool running. */
    data object Working : Line {
        override val key: String get() = "working"
    }
}

/** The rows: each turn's items, then its changes once the turn is over (or as they come, for an earlier turn). */
private fun rows(state: ExternalChatState, changed: Map<String, List<TrackedChange>>): List<Line> {
    val items = state.transcript.items
    val out = ArrayList<Line>(items.size + changed.size)
    var turn: String? = null
    fun close() {
        turn?.let { t -> changed[t]?.takeIf { it.isNotEmpty() }?.let { out += Line.Changes(t, it) } }
    }
    items.forEachIndexed { i, item ->
        if (item is ExternalItem.User) {
            close()
            turn = item.key
        }
        out += Line.Item(item, streaming = state.working && i == items.lastIndex && item is ExternalItem.Agent)
    }
    close()
    val toolRunning = items.any { it is ExternalItem.Tool && (it.call.status == AcpToolStatus.PENDING || it.call.status == AcpToolStatus.IN_PROGRESS) }
    if (state.working && !toolRunning && items.lastOrNull() !is ExternalItem.Agent) out += Line.Working
    return out
}

@Composable
internal fun Transcript(state: ExternalChatState, changed: Map<String, List<TrackedChange>>, changeActions: ChangeActions, agentName: String, padding: PaddingValues) {
    val rows = remember(state.transcript, state.working, changed) { rows(state, changed) }
    val list = rememberLazyListState()
    // Follows the agent while it writes.
    LaunchedEffect(rows.size, state.transcript.items.lastOrNull()) { if (rows.isNotEmpty()) list.animateScrollToItem(rows.lastIndex) }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = list,
        contentPadding = PaddingValues(
            start = Spacing.lg,
            end = Spacing.lg,
            top = padding.calculateTopPadding() + Spacing.sm,
            bottom = padding.calculateBottomPadding() + Spacing.lg,
        ),
        verticalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        items(rows, key = { it.key }) { row -> TranscriptLine(row, changeActions, agentName) }
    }
}

@Composable
private fun TranscriptLine(row: Line, changeActions: ChangeActions, agentName: String) {
    when (row) {
        Line.Working -> WorkingStatusLine(stringResource(R.string.external_working, agentName), Modifier.fillMaxWidth())
        is Line.Changes -> ChangesCard(ChatItem.Changes(row.key, row.turn, row.files), changeActions)
        is Line.Item -> when (val item = row.item) {
            is ExternalItem.User -> UserMessage(item.text)
            is ExternalItem.Agent -> if (row.streaming) StreamingAssistantMarkdown(item.text) else SelectionContainer { AssistantMarkdown(item.text) }
            is ExternalItem.Thought -> ThoughtRow(ChatItem.Thought(item.key, item.text, durationMs = 0, inSteps = false))
            is ExternalItem.Tool -> ToolCallCard(item.call)
            is ExternalItem.Notice -> NoticeLine(item)
        }
    }
}

@Composable
private fun UserMessage(text: String) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = UserBubbleShape,
            modifier = Modifier.widthIn(max = Sizes.readable),
        ) {
            SelectionContainer { Text(text, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md), style = LocusType.rowTitle) }
        }
    }
}

@Composable
private fun NoticeLine(item: ExternalItem.Notice) {
    StatusLine(noticeText(item), noticeTone(item.kind), Modifier.fillMaxWidth())
}

@Composable
private fun noticeText(item: ExternalItem.Notice): String = when (item.kind) {
    ExternalItem.Notice.Kind.STOPPED -> stringResource(R.string.external_notice_stopped)
    ExternalItem.Notice.Kind.REFUSED -> stringResource(R.string.external_notice_refused)
    ExternalItem.Notice.Kind.LIMIT -> stringResource(R.string.external_notice_limit)
    ExternalItem.Notice.Kind.RESUMED -> stringResource(R.string.external_notice_resumed)
    ExternalItem.Notice.Kind.NEW_SESSION -> stringResource(R.string.external_notice_new_session)
    ExternalItem.Notice.Kind.ENDED -> item.detail?.let { stringResource(R.string.external_notice_ended_detail, it) } ?: stringResource(R.string.external_notice_ended)
    ExternalItem.Notice.Kind.FAILED -> item.detail?.let { stringResource(R.string.external_notice_failed_detail, it) } ?: stringResource(R.string.external_notice_failed)
}

private fun noticeTone(kind: ExternalItem.Notice.Kind): Tone = when (kind) {
    ExternalItem.Notice.Kind.FAILED, ExternalItem.Notice.Kind.ENDED -> Tone.Critical
    ExternalItem.Notice.Kind.REFUSED, ExternalItem.Notice.Kind.LIMIT, ExternalItem.Notice.Kind.NEW_SESSION -> Tone.Caution
    else -> Tone.Neutral
}
