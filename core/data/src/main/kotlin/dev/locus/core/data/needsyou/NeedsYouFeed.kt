package dev.locus.core.data.needsyou

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.browser.HandOver
import dev.locus.core.model.TaskReceipt
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.attention.AgentAsks
import dev.locus.core.data.attention.Attention
import dev.locus.core.data.attention.attentionOf
import dev.locus.core.data.agent.BudgetPause
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.tasks.modelGone
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskRunOutcome

/**
 * Everything that needs the user, in one place on home (docs/design/needs-you.md): what is waiting in a chat now,
 * what scheduled and triggered runs proposed, and their results since the user last looked. What asks
 * for an answer is oldest first, so nothing comes in above a card being read; results are newest first. A locked chat's item keeps its place but says nothing about itself ([redacted]), as in the chat list.
 */
data class NeedsYouFeed(
    val waiting: List<Waiting> = emptyList(),
    val proposals: List<ProposalItem> = emptyList(),
    val results: List<ResultItem> = emptyList(),
) {
    /** What still needs a decision or a read: waiting items, proposals that can be approved, unread results. */
    val count: Int get() = waiting.size + proposals.count { it.state == ProposalState.WAITING } + results.size

    val isEmpty: Boolean get() = waiting.isEmpty() && proposals.isEmpty() && results.isEmpty()
}

/** Something a chat is waiting on right now: an approval, a question, a budget pause or its browser handed over. */
sealed interface Waiting {
    val chatId: String
    val chatTitle: String

    /** A locked chat this session hasn't unlocked: shown as "Locked chat", with nothing of what it asks. */
    val redacted: Boolean

    /** When Needs you first saw it, for the order. */
    val since: Long

    /** Its key in a list. */
    val key: String

    /** [parked]: its run stopped waiting and goes on when it's answered (docs/design/approvals-waiting.md, "Parked approvals"). */
    data class Approval(
        val request: ApprovalRequest,
        override val chatTitle: String,
        override val redacted: Boolean,
        override val since: Long,
        val parked: Boolean = false,
    ) : Waiting {
        override val chatId: String get() = request.conversationId
        override val key: String get() = "approval:${request.key}"
    }

    data class Question(val question: UserQuestion, override val chatTitle: String, override val redacted: Boolean, override val since: Long) : Waiting {
        override val chatId: String get() = question.chatId
        override val key: String get() = "question:${question.key}"
    }

    data class Budget(override val chatId: String, val pause: BudgetPause, override val chatTitle: String, override val redacted: Boolean, override val since: Long) : Waiting {
        override val key: String get() = "budget:$chatId"
    }

    /**
     * Its agent handed the browser over ([handOver]). A sign-in code can be typed on its card here as in the chat
     * (docs/design/browser.md); null in a locked chat, which says neither the site nor what is asked.
     */
    data class Browser(override val chatId: String, val handOver: HandOver?, override val chatTitle: String, override val since: Long) : Waiting {
        override val redacted: Boolean get() = handOver == null
        override val key: String get() = "browser:$chatId"
    }

    /**
     * A coding agent's permission request, question or sign-in ([ask]). Answered in its chat: the row says what it
     * asks and opens the chat (its notification answers the simple ones).
     */
    data class Agent(val ask: Attention, override val chatTitle: String, override val redacted: Boolean, override val since: Long) : Waiting {
        override val chatId: String get() = ask.chatId
        override val key: String get() = "agent:${ask.key}"
    }
}

/** How a proposal shows in Needs you. */
enum class ProposalState {
    /** Approve or Decline. */
    WAITING,

    /** Approved; running now. */
    RUNNING,

    /** Too old: shown so the user knows it never ran, with Dismiss. */
    EXPIRED,

    /** Approved, but it failed or Locus's checks stopped it; with Dismiss. */
    FAILED,

    /** Locus closed while it ran; it may or may not have happened. With Dismiss. */
    INTERRUPTED,

    /** It came back with a restored backup and can't be run. With Dismiss. */
    STALE,
}

data class ProposalItem(val proposal: Proposal, val state: ProposalState, val chatTitle: String, val redacted: Boolean) {
    val key: String get() = "proposal:${proposal.id}"
}

/** A scheduled or triggered run's result the user hasn't opened yet: its task, how it ended, and its receipt. */
data class ResultItem(
    val taskId: String,
    val title: String,
    val outcome: TaskRunOutcome?,
    val summary: String?,
    val receipt: TaskReceipt?,
    val at: Long,
    val chatId: String,
    val eventTriggered: Boolean,
    val redacted: Boolean,
    /** It failed because the provider no longer has its model: the user has to pick another. */
    val modelGone: Boolean = false,
) {
    val key: String get() = "result:$taskId"
}

/**
 * Builds the feed. Pure, so ordering and redaction are tested on the JVM. [states] are the runner's per-chat states
 * (approvals, questions, budget pauses); [titles] the chats' titles by id; [receipts] the latest receipt of each
 * result's chat; [firstSeen] when an item (by key) was first seen, for the waiting list's order.
 */
fun needsYouFeed(
    states: Map<String, RunState>,
    proposals: List<Proposal>,
    tasks: List<ScheduledTask>,
    titles: Map<String, String>,
    receipts: Map<String, TaskReceipt?>,
    lock: AppLockStatus,
    now: Long,
    /** What the coding agents' chats ask, by chat id ([dev.locus.core.data.acp.ExternalAgents.asks]). */
    agents: Map<String, AgentAsks> = emptyMap(),
    /** The chats whose browser waits for the user ([dev.locus.core.data.browser.chatHandOvers]). */
    handOvers: Map<String, HandOver> = emptyMap(),
    firstSeen: (String) -> Long,
): NeedsYouFeed {
    fun title(id: String) = titles[id].orEmpty()
    val waiting = buildList {
        states.forEach { (chatId, state) ->
            val redact = lock.redactInApp(chatId)
            state.approvals.forEach { r ->
                val key = "approval:${r.key}"
                add(Waiting.Approval(r, title(chatId), redact, firstSeen(key), parked = r.key == state.parked?.request?.key))
            }
            state.questions.forEach { q ->
                add(Waiting.Question(q, title(q.chatId), lock.redactInApp(q.chatId), firstSeen("question:${q.key}")))
            }
            state.budgetPause?.let { pause -> add(Waiting.Budget(chatId, pause, title(chatId), redact, firstSeen("budget:$chatId"))) }
        }
        handOvers.forEach { (chatId, h) ->
            add(Waiting.Browser(chatId, h.takeUnless { lock.redactInApp(chatId) }, title(chatId), firstSeen("browser:$chatId")))
        }
        attentionOf(emptyMap(), agents).forEach { ask ->
            add(Waiting.Agent(ask, title(ask.chatId), lock.redactInApp(ask.chatId), firstSeen("agent:${ask.key}")))
        }
    }.distinctBy { it.key }.sortedWith(compareBy<Waiting> { it.since }.thenBy { it.key })
    val shown = proposals.mapNotNull { p ->
        val state = when (p.status) {
            ProposalStatus.PENDING -> if (p.expired(now)) ProposalState.EXPIRED else ProposalState.WAITING
            ProposalStatus.RUNNING -> ProposalState.RUNNING
            ProposalStatus.FAILED -> ProposalState.FAILED
            ProposalStatus.INTERRUPTED -> ProposalState.INTERRUPTED
            ProposalStatus.STALE -> ProposalState.STALE
            // Done or declined: settled, their outcome is in the chat.
            ProposalStatus.DONE, ProposalStatus.DECLINED -> null
        } ?: return@mapNotNull null
        ProposalItem(p, state, title(p.conversationId), lock.redactInApp(p.conversationId))
    }.sortedWith(compareBy<ProposalItem> { it.proposal.createdAt }.thenBy { it.proposal.id })
    val results = tasks.filter { it.resultUnread && it.lastConversationId in titles }
        .sortedWith(compareByDescending<ScheduledTask> { it.lastRunAt }.thenBy { it.id })
        .map { t ->
            val chat = t.lastConversationId!!
            ResultItem(
                taskId = t.id,
                title = t.title,
                outcome = t.lastOutcome,
                summary = t.lastSummary,
                receipt = receipts[chat],
                at = t.lastRunAt!!,
                chatId = chat,
                eventTriggered = t.eventTriggered,
                redacted = lock.redactInApp(chat),
                modelGone = t.enabled && t.modelGone,
            )
        }
    return NeedsYouFeed(waiting, shown, results)
}
