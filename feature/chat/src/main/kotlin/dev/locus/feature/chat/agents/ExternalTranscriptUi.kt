package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.feature.chat.ArchivedReplyText
import dev.locus.feature.chat.ReplyRef
import dev.locus.feature.chat.ChangeActions
import dev.locus.feature.chat.ChangesCard
import dev.locus.feature.chat.ChatItem
import dev.locus.feature.chat.R
import dev.locus.feature.chat.ReadAloud
import dev.locus.feature.chat.StreamingAssistantMarkdown
import dev.locus.feature.chat.ThoughtRow
import dev.locus.feature.chat.UserBubble
import dev.locus.feature.chat.rememberReadAloud

@Composable
internal fun Transcript(
    state: ExternalChatState,
    changed: Map<String, List<TrackedChange>>,
    changeActions: ChangeActions,
    agentName: String,
    padding: PaddingValues,
    extras: TranscriptExtras = TranscriptExtras(),
) {
    val rows = remember(state.transcript, state.working, changed) { externalRows(state, changed) }
    val list = rememberLazyListState()
    val readAloud = rememberReadAloud()
    LaunchedEffect(state.working) { if (state.working) readAloud.stop() }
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
        items(rows, key = { it.key }, contentType = { it::class }) { row ->
            // The live line goes without fading, as the normal chat's live turn does: a fading row the reply
            // replaces while the list scrolls can be left drawn over the reply.
            val transient = row is ExternalRow.Working || row is ExternalRow.Live
            Box(if (transient) Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null) else Modifier.animateItem()) {
                TranscriptLine(row, state, changeActions, agentName, extras, readAloud, rows)
            }
        }
    }
}

@Composable
private fun TranscriptLine(row: ExternalRow, state: ExternalChatState, changeActions: ChangeActions, agentName: String, extras: TranscriptExtras, readAloud: ReadAloud, rows: List<ExternalRow>) {
    when (row) {
        ExternalRow.Working -> WorkingStatusLine(stringResource(R.string.external_working, agentName), Modifier.fillMaxWidth())
        is ExternalRow.Live -> WorkingStatusLine(row.title.ifBlank { stringResource(R.string.external_working, agentName) }, Modifier.fillMaxWidth())
        is ExternalRow.Changes -> ChangesCard(ChatItem.Changes(row.key, row.turn, row.files), changeActions)
        // The normal chat's bubble, as in an imported archive: copy, no edit or fork (the agent keeps its own history).
        is ExternalRow.User -> UserBubble(row.item.text, row.item.attachments.map { it.asPart() }, onEdit = {}, archive = true)
        is ExternalRow.Reply -> Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            if (row.text.isNotBlank()) {
                if (row.streaming) {
                    StreamingAssistantMarkdown(row.text)
                } else {
                    ArchivedReplyText(
                        row.text, reading = readAloud.reading == row.key, onReadAloud = { readAloud.toggle(row.key, row.text) },
                        report = ReplyRef(row.key, externalModel(state, agentName), prompt = { externalPromptBefore(rows, row.key) }),
                    )
                }
            }
            ReplyFiles(row.item.files, row.refs, extras.files)
        }
        is ExternalRow.Thought -> ThoughtRow(ChatItem.Thought(row.item.key, row.item.text, durationMs = 0, inSteps = false))
        is ExternalRow.Steps -> ExternalSteps(row, state.working, state.terminals, extras.files, extras.tools)
        is ExternalRow.Notice -> NoticeLine(row.item)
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
    ExternalItem.Notice.Kind.RESUMED_WITHOUT_HISTORY -> stringResource(R.string.external_notice_resumed_without_history)
    ExternalItem.Notice.Kind.NEW_SESSION -> stringResource(R.string.external_notice_new_session)
    ExternalItem.Notice.Kind.ENDED -> item.detail?.let { stringResource(R.string.external_notice_ended_detail, it) } ?: stringResource(R.string.external_notice_ended)
    ExternalItem.Notice.Kind.FAILED -> item.detail?.let { stringResource(R.string.external_notice_failed_detail, it) } ?: stringResource(R.string.external_notice_failed)
}

private fun noticeTone(kind: ExternalItem.Notice.Kind): Tone = when (kind) {
    ExternalItem.Notice.Kind.FAILED, ExternalItem.Notice.Kind.ENDED -> Tone.Critical
    ExternalItem.Notice.Kind.REFUSED, ExternalItem.Notice.Kind.LIMIT, ExternalItem.Notice.Kind.NEW_SESSION -> Tone.Caution
    else -> Tone.Neutral
}

/** The model a coding agent's reply came from, for a report: the agent, and its model option when it has one ("claude-code · sonnet"). */
internal fun externalModel(state: ExternalChatState, agentName: String): String {
    val agent = state.agent?.name?.ifBlank { null } ?: agentName
    val model = state.options.firstOrNull { it.category == "model" || it.id == "model" }?.current?.ifBlank { null }
    return if (model == null) agent else "$agent · $model"
}

/** The user's message before reply [key] in a coding agent's transcript. */
internal fun externalPromptBefore(rows: List<ExternalRow>, key: String): String? {
    val at = rows.indexOfFirst { it.key == key }
    if (at < 0) return null
    return rows.subList(0, at).filterIsInstance<ExternalRow.User>().lastOrNull()?.item?.text?.ifBlank { null }
}
