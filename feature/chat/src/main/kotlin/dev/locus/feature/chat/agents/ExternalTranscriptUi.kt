package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.feature.chat.TranscriptFollower
import dev.locus.feature.chat.ArchivedReplyText
import dev.locus.feature.chat.ReplyRef
import dev.locus.feature.chat.ChangesCard
import dev.locus.feature.chat.ChatItem
import dev.locus.feature.chat.ChatTranscriptList
import dev.locus.feature.chat.LocalLinkContext
import dev.locus.feature.chat.R
import dev.locus.feature.chat.StreamingAssistantMarkdown
import dev.locus.feature.chat.replyShows
import dev.locus.feature.chat.ThoughtRow
import dev.locus.feature.chat.UserBubble

/**
 * The agent's transcript in the frame every chat shares ([ChatTranscriptList]): stable keys, the normal chat's
 * spacing, a search result washed ([flashKey]), each row drawn by [row] (the agent's renderer by default).
 */
@Composable
internal fun Transcript(
    rows: List<ExternalRow>,
    list: LazyListState,
    parts: TranscriptParts,
    top: Dp,
    bottom: Dp,
    flashKey: String? = null,
    /** Told about a mouse wheel over the list. */
    follower: TranscriptFollower? = null,
    row: @Composable (ExternalRow) -> Unit = { TranscriptLine(it, parts) },
) {
    val working = rows.any { it is ExternalRow.Working || it is ExternalRow.Live || (it as? ExternalRow.Reply)?.streaming == true }
    LaunchedEffect(working) { if (working) parts.readAloud.stop() }
    CompositionLocalProvider(LocalLinkContext provides parts.links, dev.locus.feature.chat.LocalQuoteHandler provides parts.quote) {
        ChatTranscriptList(
            list, rows, key = { it.key }, contentType = { it::class },
            top = top, bottom = bottom, flashKey = flashKey,
            // The live line and the reply being written go without fading, as the normal chat's live turn does: a
            // fading row the reply replaces while the list scrolls can be left drawn over the reply.
            instant = { it is ExternalRow.Working || it is ExternalRow.Live || (it as? ExternalRow.Reply)?.streaming == true },
            replying = working,
            follower = follower,
            row = row,
        )
    }
}

@Composable
internal fun TranscriptLine(row: ExternalRow, parts: TranscriptParts) {
    parts.live.probe?.let { probe -> SideEffect { probe(row.key) } }
    when (row) {
        ExternalRow.Working -> WorkingStatusLine(stringResource(R.string.external_working, parts.agentName), Modifier.fillMaxWidth())
        is ExternalRow.Live -> WorkingStatusLine(row.title.ifBlank { stringResource(R.string.external_working, parts.agentName) }, Modifier.fillMaxWidth(), maxLines = 2)
        is ExternalRow.Changes -> ChangesCard(ChatItem.Changes(row.key, row.turn, row.files), parts.changeActions)
        is ExternalRow.User -> UserLine(row, parts.extras.fullTexts)
        is ExternalRow.Reply -> CompositionLocalProvider(LocalLinkContext provides parts.links.copy(outsideContent = row.outside)) { ReplyLine(row, parts) }
        is ExternalRow.Thought -> Column {
            LiveThought(row.item, parts.live, inSteps = false)
            ShortenedNote(row.item, parts.extras.fullTexts)
        }
        is ExternalRow.Steps -> CompositionLocalProvider(LocalLinkContext provides parts.links.copy(outsideContent = row.outside)) {
            ExternalSteps(row, parts.live, parts.extras)
        }
        is ExternalRow.Notice -> NoticeLine(row.item)
        is ExternalRow.Queued -> QueuedLine(row, parts.agentName, parts.queue)
        is ExternalRow.Receipt -> TurnReceiptLine(row)
    }
}

/** The normal chat's bubble, as in an imported archive: copy, no edit or fork (the agent keeps its own history). */
@Composable
private fun UserLine(row: ExternalRow.User, fullTexts: Map<String, java.io.File>) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        UserBubble(row.item.text, row.item.attachments.map { it.asPart() }, onEdit = {}, archive = true)
        ShortenedNote(row.item, fullTexts)
        // It never reached the agent: the dock's banner offers Send again and Discard.
        if (row.notSent) Text(stringResource(R.string.external_not_sent), style = LocusType.chip, color = Locus.colors.critical)
    }
}

/** The agent's reply: while it's written, from the live stream (only this recomposes per chunk); then as saved, with its files. */
@Composable
private fun ReplyLine(row: ExternalRow.Reply, parts: TranscriptParts) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        if (row.streaming) {
            LiveReply(parts.live, parts.agentName)
        } else if (row.text.isNotBlank()) {
            // Report and Hide in its menu, as a Locus reply has (docs/design/report-reply.md).
            ArchivedReplyText(
                row.text, reading = parts.readAloud.reading == row.key, onReadAloud = { parts.readAloud.toggle(row.key, row.text) },
                report = ReplyRef(row.key, parts.reportModel, prompt = { externalPromptBefore(parts.rows, row.key) }),
            )
            ShortenedNote(row.item, parts.extras.fullTexts)
        }
        ReplyFiles(row, parts.extras.files)
    }
}

/**
 * The reply being written: reads the stream here, so only this recomposes as it grows. Until it has something to
 * draw ([replyShows]), the working line it replaced stays, in its place.
 */
@Composable
private fun LiveReply(live: LiveParts, agentName: String) {
    val text = live.streamed()
    live.probe?.let { probe -> SideEffect { probe(LIVE_REPLY) } }
    if (replyShows(text)) {
        StreamingAssistantMarkdown(text, quotable = true)
    } else {
        WorkingStatusLine(stringResource(R.string.external_working, agentName), Modifier.fillMaxWidth())
    }
}

@Composable
private fun NoticeLine(item: ExternalItem.Notice) {
    // Wraps: a note that says why earlier messages aren't shown, or an agent's error, is read whole.
    WrappingStatusLine(noticeText(item), noticeTone(item.kind), Modifier.fillMaxWidth(), maxLines = NOTICE_LINES)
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

private const val NOTICE_LINES = 3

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

/** The thought [item] as it stands: while the agent writes it, its text comes from [live] and only this redraws. */
@Composable
internal fun LiveThought(item: ExternalItem.Thought, live: LiveParts, inSteps: Boolean, modifier: Modifier = Modifier) {
    val text = live.steps().text(item)
    live.probe?.let { probe -> SideEffect { probe(LIVE_THOUGHT + item.key) } }
    ThoughtRow(ChatItem.Thought(item.key, text, durationMs = 0, inSteps = inSteps), modifier)
}

/** What [LiveParts.probe] is told when the live reply's text is drawn. */
internal const val LIVE_REPLY = "live-reply"

/** What [LiveParts.probe] is told, before the thought's key, when a thought's text is drawn. */
internal const val LIVE_THOUGHT = "live-thought:"
