package dev.locus.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.data.acp.title
import dev.locus.core.data.agent.ProposalApproval
import dev.locus.core.data.attention.Attention
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.ProposalItem
import dev.locus.core.data.needsyou.ProposalState
import dev.locus.core.data.needsyou.ResultItem
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Radius
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.WorkingMark
import dev.locus.core.designsystem.fill
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.designsystem.shownChatTitle
import dev.locus.core.ui.ApprovalCard
import dev.locus.core.ui.NotificationsOffLine

/** What Needs you's buttons do (docs/design/needs-you.md); home wires them to [ConversationsViewModel]. */
internal class NeedsYouActions(
    /** A live approval answered in place, as in its chat. */
    val onAnswer: (callId: String, answer: ApprovalAnswer) -> Unit = { _, _ -> },
    val onApprove: (proposalId: String) -> Unit = {},
    val onDecline: (proposalId: String) -> Unit = {},
    /** Clears an expired, failed, interrupted or restored proposal. */
    val onDismiss: (proposalId: String) -> Unit = {},
    /** Opens a chat (a question, a budget pause, a locked chat's item, a settled proposal). */
    val onOpenChat: (chatId: String) -> Unit = {},
    /** Opens a result's chat and marks it read. */
    val onOpenResult: (ResultItem) -> Unit = {},
    /** Marks a result read without opening it. */
    val onMarkRead: (taskId: String) -> Unit = {},
    val onMarkAllRead: () -> Unit = {},
    /** Opens Tasks, where the model of these results' tasks is changed, and marks them read. */
    val onChooseModel: (List<ResultItem>) -> Unit = {},
)

/** How many proposals show before "Show N more". */
private const val PROPOSALS_FOLD = 3

/** What a tap on Approve did, for the one feedback line. */
internal fun approvalMessage(result: ProposalApproval): Pair<UiText, Tone> = when (result) {
    ProposalApproval.Ran -> UiText.Res(R.string.chat_needs_you_ran) to Tone.Live
    is ProposalApproval.Failed -> UiText.Res(R.string.chat_needs_you_ran_failed) to Tone.Critical
    is ProposalApproval.Blocked -> UiText.Res(R.string.chat_needs_you_blocked) to Tone.Caution
    ProposalApproval.Expired -> UiText.Res(R.string.chat_needs_you_expired_message) to Tone.Caution
    ProposalApproval.Gone -> UiText.Res(R.string.chat_needs_you_gone) to Tone.Neutral
    ProposalApproval.Busy -> UiText.Res(R.string.chat_needs_you_busy) to Tone.Caution
}

/**
 * Where Home's asks stand while it is open: each keeps its place, and one that comes in later goes under them all, whatever
 * order a fresh Home would have ([needsYouAsks]). So nothing comes in above a card being read. The [heading] over several, a
 * line of its own, stays or stays away for the same reason until none is left.
 */
internal class AskPlaces {
    private var places = emptyList<String>()
    var heading = false
        private set

    fun order(asks: List<NeedsYouAsk>): List<NeedsYouAsk> {
        val byKey = asks.associateBy { it.key }
        val stay = places.filter(byKey::containsKey)
        if (stay.isEmpty()) heading = asks.size > 1
        places = stay + (byKey.keys - stay.toSet())
        return places.map(byKey::getValue)
    }
}

/** One thing the user has to answer: [content] draws it as the piece at an index of so many, all on one amber surface. */
internal class NeedsYouAsk(val key: String, val content: @Composable (index: Int, count: Int) -> Unit)

/**
 * What waits for the user now, in the order Home opens with, each kind oldest first: requests answered in place on the chat's own card, a browser
 * handed over, what is answered in its chat, what scheduled and triggered runs propose (three, or [allProposals]), then the
 * tasks that can't run because their model is gone.
 */
internal fun needsYouAsks(feed: NeedsYouFeed, actions: NeedsYouActions, now: Long, allProposals: Boolean): List<NeedsYouAsk> {
    val cards = feed.waiting.filter { !it.redacted && it is Waiting.Approval }
    val handOvers = feed.waiting.filter { !it.redacted && it is Waiting.Browser }
    val rows = feed.waiting - cards.toSet() - handOvers.toSet()
    val proposals = feed.waitingProposals.let { if (allProposals) it else it.take(PROPOSALS_FOLD) }
    return (cards + handOvers + rows).map { w -> NeedsYouAsk(w.key) { i, n -> WaitingPiece(w, actions, i, n) } } +
        proposals.map { p -> NeedsYouAsk(p.key) { i, n -> ProposalPiece(p, actions, now, i, n) } } +
        listOfNotNull(feed.withoutModel.takeIf { it.isNotEmpty() }?.let { NeedsYouAsk("model-gone") { i, n -> ModelGonePiece(it, actions, i, n) } })
}

/** Unread results of tasks that fail until the user picks another model: one ask for all of them, not a tile each. */
internal val NeedsYouFeed.withoutModel: List<ResultItem> get() = results.filter { it.modelGone && !it.redacted }

private val NeedsYouFeed.waitingProposals: List<ProposalItem> get() = proposals.filter { it.state == ProposalState.WAITING }

/** How many things wait for an answer, the folded proposals too. */
private val NeedsYouFeed.asks: Int get() = waiting.size + waitingProposals.size + (if (withoutModel.isEmpty()) 0 else 1)

/**
 * Home's first section (docs/design/needs-you.md): the [needsYouAsks] as one amber surface. With more than one a heading counts them.
 * [places] keeps them where they are while the user looks.
 * A locked chat's says only that a locked chat needs the user; the tap opens it, which asks for the unlock.
 */
internal fun LazyListScope.needsYouSection(feed: NeedsYouFeed, actions: NeedsYouActions, now: Long, allProposals: Boolean = false, places: AskPlaces = AskPlaces(), onFold: () -> Unit = {}) {
    val asks = places.order(needsYouAsks(feed, actions, now, allProposals))
    if (asks.isEmpty()) return
    if (places.heading) {
        item(key = "needs-you-label") { SectionLabel(pluralStringResource(R.plurals.chat_home_needs_you, feed.asks, feed.asks), large = true) }
    }
    asks.forEachIndexed { i, ask -> item(key = ask.key) { ask.content(i, asks.size) } }
    val proposals = feed.waitingProposals.size
    val approves = feed.waiting.any { it is Waiting.Approval && !it.redacted } || proposals > 0
    item(key = "needs-you-end") {
        Column(Modifier.padding(bottom = Spacing.md)) {
            if (proposals > PROPOSALS_FOLD) FoldToggle(proposals, PROPOSALS_FOLD, allProposals, onFold)
            // With notifications off, what comes next would wait unseen while Locus is in the background. An approval's card says it itself.
            if (!approves) NotificationsOffLine(Modifier.padding(top = Spacing.xs))
        }
    }
}

/** Something a chat waits on: a card where Home can answer it, else a row that opens the chat. */
@Composable
private fun WaitingPiece(w: Waiting, actions: NeedsYouActions, index: Int, count: Int) {
    val chat = w.chatTitle.takeIf { it.isNotBlank() }?.let { shownChatTitle(it) }
    val byline = chat?.let { stringResource(R.string.chat_needs_you_in_chat, it) }
    // Whose chat asks stands over the action, unless that line says something the chat's own card says as well.
    val named = w is Waiting.Approval && !w.parked && w.request.origin == null
    when {
        w is Waiting.Approval && !w.redacted -> ApprovalCard(
            w.request,
            onAnswer = { id, allowed -> actions.onAnswer(id, if (allowed) ApprovalAnswer.ALLOW else ApprovalAnswer.DENY) },
            onRemember = actions.onAnswer,
            // A parked one says its task stopped for it (docs/design/approvals-waiting.md, "Parked approvals").
            title = if (w.parked) stringResource(R.string.chat_parked_title) else chat.takeIf { named },
            byline = byline.takeIf { !named },
            index = index,
            count = count,
            diffHighlighter = ChatDiffHighlighter,
        )
        w is Waiting.Browser && w.handOver != null -> HandOverCard(w.handOver!!, { actions.onOpenChat(w.chatId) }, inNeedsYou = true, byline = byline, index = index, count = count)
        else -> AskPiece(index, count) { if (w.redacted) LockedRow(stringResource(R.string.chat_needs_you_locked_waiting), w.chatId, actions) else WaitingRow(w, actions) }
    }
}

/** Tasks whose model is gone: which, and that another has to be picked. The tap leads to where that is done. */
@Composable
private fun ModelGonePiece(tasks: List<ResultItem>, actions: NeedsYouActions, index: Int, count: Int) = AskPiece(index, count) {
    ListRow(
        title = tasks.singleOrNull()?.title ?: pluralStringResource(R.plurals.chat_needs_you_model_gone_tasks, tasks.size, tasks.size),
        titleMaxLines = 3,
        subtitle = stringResource(R.string.chat_needs_you_model_gone),
        subtitleMaxLines = 3,
        onClick = { actions.onChooseModel(tasks) },
        leading = { ShapedIcon(LocusIcons.Alert, tone = Tone.Caution) },
        trailing = { RowChevron() },
        strong = true,
    )
}

/** A row among the asks: amber as they are. */
@Composable
private fun AskPiece(index: Int, count: Int, content: @Composable () -> Unit) =
    JoinedPiece(index, count, color = Tone.Caution.fill(), corner = Radius.state, content = content)

/** A locked chat's item: its place and that it waits, nothing of what it is. */
@Composable
private fun LockedRow(status: String, chatId: String, actions: NeedsYouActions) {
    ListRow(
        title = stringResource(R.string.chat_lock_hidden_title),
        subtitle = status,
        onClick = { actions.onOpenChat(chatId) },
        leading = { ShapedIcon(LocusIcons.Lock, tone = Tone.Caution, contentDescription = stringResource(R.string.chat_lock_locked_description)) },
        trailing = { RowChevron() },
        strong = true,
    )
}

/** What is answered in its chat: a question, a budget pause, a coding agent's ask. */
@Composable
private fun WaitingRow(w: Waiting, actions: NeedsYouActions) {
    val chat = shownChatTitle(w.chatTitle).ifBlank { stringResource(R.string.chat_needs_you_untitled) }
    val (icon, title, status) = when (w) {
        is Waiting.Question -> Triple(LocusIcons.Chats, w.question.question, stringResource(R.string.chat_needs_you_question))
        is Waiting.Budget -> Triple(LocusIcons.Gauge, chat, stringResource(R.string.chat_needs_you_budget))
        is Waiting.Agent -> agentAsk(w.ask)
        else -> Triple(LocusIcons.Alert, chat, stringResource(R.string.chat_home_needs_your_approval))
    }
    ListRow(
        title = title.ifBlank { chat },
        titleMaxLines = 3,
        onClick = { actions.onOpenChat(w.chatId) },
        leading = { ShapedIcon(icon, tone = Tone.Caution) },
        trailing = { RowChevron() },
        strong = true,
        meta = {
            SupportingText(status, maxLines = 2)
            if (w.chatTitle.isNotBlank() && title != chat) SupportingText(chat, maxLines = 1)
        },
    )
}

/** What a coding agent asks, and who. */
@Composable
private fun agentAsk(ask: Attention): Triple<ImageVector, String, String> = when (ask) {
    is Attention.AgentPermission ->
        Triple(LocusIcons.Terminal, ask.permission.call.title, stringResource(if (ask.plan) R.string.chat_needs_you_agent_plan else ask.permission.title, ask.agent))
    is Attention.AgentQuestion -> Triple(LocusIcons.Chats, ask.question.request.message, stringResource(R.string.chat_needs_you_agent_question, ask.agent))
    is Attention.AgentSignIn -> Triple(LocusIcons.Key, stringResource(R.string.chat_needs_you_agent_sign_in_title, ask.agent), stringResource(R.string.chat_needs_you_agent_sign_in))
    else -> Triple(LocusIcons.Terminal, "", stringResource(R.string.chat_home_needs_your_approval))
}

@Composable
private fun ProposalPiece(item: ProposalItem, actions: NeedsYouActions, now: Long, index: Int, count: Int) {
    val p = item.proposal
    if (item.redacted) {
        AskPiece(index, count) { LockedRow(stringResource(R.string.chat_needs_you_locked_proposal), p.conversationId, actions) }
        return
    }
    ApprovalCard(
        p.request(),
        // The card names it by its key; the proposal is answered by its own id.
        onAnswer = { _, allowed -> if (allowed) actions.onApprove(p.id) else actions.onDecline(p.id) },
        // A proposal is approved once: its card offers nothing to remember.
        onRemember = { _, _ -> actions.onApprove(p.id) },
        title = stringResource(R.string.chat_needs_you_proposes, p.source),
        byline = proposedLine(p.createdAt, p.expiresAt, now),
        allowLabel = stringResource(R.string.chat_needs_you_approve),
        denyLabel = stringResource(R.string.chat_needs_you_decline),
        index = index,
        count = count,
    )
}

/** "Proposed 2 hours ago · expires in 6 days". */
@Composable
private fun proposedLine(createdAt: Long, expiresAt: Long, now: Long): String {
    val proposed = relativeTime(createdAt, now)
    val days = ((expiresAt - now) / DAY_MS).toInt()
    return if (days < 1) stringResource(R.string.chat_needs_you_expires_today, proposed)
    else pluralStringResource(R.plurals.chat_needs_you_expires_in, days, days, proposed)
}

private const val DAY_MS = 24L * 60 * 60 * 1000

/** Proposals that need no answer any more: running after a yes, too old, or ended without running as planned. Quiet rows under the doors. */
internal fun LazyListScope.settledProposals(feed: NeedsYouFeed, actions: NeedsYouActions, now: Long) {
    val settled = feed.proposals.filter { it.state != ProposalState.WAITING }.asReversed()
    if (settled.isEmpty()) return
    item(key = "settled-proposals") {
        JoinedList(Modifier.padding(top = Spacing.md)) { settled.forEach { item -> piece { SettledRow(item, actions, now) } } }
    }
}

@Composable
private fun SettledRow(item: ProposalItem, actions: NeedsYouActions, now: Long) {
    val p = item.proposal
    val status = when (item.state) {
        ProposalState.RUNNING -> stringResource(R.string.chat_needs_you_running)
        ProposalState.EXPIRED -> stringResource(R.string.chat_needs_you_expired, relativeTime(p.expiresAt, now))
        ProposalState.FAILED -> stringResource(R.string.chat_needs_you_failed)
        ProposalState.INTERRUPTED -> stringResource(R.string.chat_needs_you_interrupted)
        else -> stringResource(R.string.chat_needs_you_stale)
    }
    ListRow(
        title = if (item.redacted) stringResource(R.string.chat_lock_hidden_title) else p.summary.lineSequence().first(),
        titleMaxLines = 2,
        onClick = { actions.onOpenChat(p.conversationId) },
        leading = { SettledMark(item) },
        strong = true,
        meta = {
            SupportingText(if (item.redacted) stringResource(R.string.chat_needs_you_locked_proposal) else status, maxLines = 3)
            if (!item.redacted) SupportingText(p.source, maxLines = 1)
        },
        trailing = if (item.state == ProposalState.RUNNING || item.redacted) null else {
            {
                IconButton(onClick = { actions.onDismiss(p.id) }) {
                    Icon(LocusIcons.Close, contentDescription = stringResource(R.string.chat_needs_you_dismiss), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
    )
}

@Composable
private fun SettledMark(item: ProposalItem) = when {
    item.redacted -> ShapedIcon(LocusIcons.Lock, contentDescription = stringResource(R.string.chat_lock_locked_description))
    item.state == ProposalState.RUNNING -> Box(Modifier.size(IconSize.shaped), contentAlignment = Alignment.Center) { WorkingMark() }
    item.state == ProposalState.FAILED -> ShapedIcon(LocusIcons.Alert, tone = Tone.Critical)
    item.state == ProposalState.INTERRUPTED -> ShapedIcon(LocusIcons.Skip, tone = Tone.Caution)
    else -> ShapedIcon(LocusIcons.Skip)
}

/** "Show 4 more" under a list folded after [shown], "Show less" once it's open; nothing when everything fits. */
@Composable
internal fun FoldToggle(total: Int, shown: Int, open: Boolean, onToggle: () -> Unit) {
    if (total <= shown) return
    TextButton(onClick = onToggle) {
        Text(if (open) stringResource(R.string.chat_needs_you_show_less) else pluralStringResource(R.plurals.chat_needs_you_show_more, total - shown, total - shown))
    }
}
