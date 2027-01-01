package dev.locus.core.data.attention

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.agent.BudgetPause
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.agent.WaitingKind

/**
 * One thing a chat waits on the user for (docs/design/needs-you.md, "One list"): Locus's own approvals, questions and
 * budget pauses, and a coding agent's permission requests (plan approval included), questions and sign-ins its
 * waiting message needs. Every surface reads the same list: the notifications, Needs you, the waiting banner and
 * Telegram's buttons.
 *
 * [key] is `chatId:id`: an agent's request ids are only unique within its own session.
 */
sealed interface Attention {
    val chatId: String

    /** Unique within its chat. */
    val id: String

    val key: String get() = "$chatId:$id"

    /** What the banner and the chat lists say it waits for. */
    val kind: WaitingKind

    /**
     * Locus's approval request (its own agent's or a helper's). [parked]: its run stopped waiting for it
     * (docs/design/approvals-waiting.md, "Parked approvals"); it alerted when it was first asked, so never again.
     */
    data class Approval(val request: ApprovalRequest, val parked: Boolean = false) : Attention {
        override val chatId: String get() = request.conversationId
        override val id: String get() = "approval:${request.key}"
        override val kind: WaitingKind get() = WaitingKind.APPROVAL
    }

    /** Locus's `ask_user` question. */
    data class Question(val question: UserQuestion) : Attention {
        override val chatId: String get() = question.chatId
        override val id: String get() = "question:${question.key}"
        override val kind: WaitingKind get() = WaitingKind.QUESTION
    }

    /** A Locus task paused at its budget, waiting for Continue or Stop. */
    data class Budget(override val chatId: String, val pause: BudgetPause) : Attention {
        override val id: String get() = "budget"
        override val kind: WaitingKind get() = WaitingKind.BUDGET
    }

    /**
     * Locus's agent handed its browser to the user (`browser_ask_user`). Only that it waits: neither the agent's words nor
     * the site are here, and a sign-in code is typed in Locus only (docs/design/browser.md, "A sign-in code, typed in the chat").
     */
    data class HandOver(override val chatId: String) : Attention {
        override val id: String get() = "browser"
        override val kind: WaitingKind get() = WaitingKind.BROWSER
    }

    /** A coding agent's permission request ([agent] is its name); Claude's plan approval is one too ([plan]). */
    data class AgentPermission(override val chatId: String, val agent: String, val permission: ExternalPermission) : Attention {
        override val id: String get() = "permission:${permission.id}"
        override val kind: WaitingKind get() = WaitingKind.APPROVAL

        /** Claude's "Ready to code?" (ExitPlanMode arrives as a switch_mode permission request). */
        val plan: Boolean get() = permission.call.kind == AcpToolKind.SWITCH_MODE

        /** The option a notification's Allow sends: the first that allows once. "Always" stays in the chat. */
        val allowOnce: String? get() = permission.options.firstOrNull { it.kind == AcpOptionKind.ALLOW_ONCE }?.id

        /**
         * The option a notification's or Telegram's Deny sends: the first that rejects once. Never "always reject",
         * which changes what the agent may do from now on: without a reject-once option there is no Deny outside the chat.
         */
        val rejectOnce: String? get() = permission.options.firstOrNull { it.kind == AcpOptionKind.REJECT_ONCE }?.id
    }

    /** A coding agent's question (elicitation/create). */
    data class AgentQuestion(override val chatId: String, val agent: String, val question: ExternalQuestion) : Attention {
        override val id: String get() = "elicitation:${question.id}"
        override val kind: WaitingKind get() = WaitingKind.QUESTION
    }

    /** A coding agent needs a sign-in before the message waiting for it can go. */
    data class AgentSignIn(override val chatId: String, val agent: String) : Attention {
        override val id: String get() = "sign-in"
        override val kind: WaitingKind get() = WaitingKind.SIGN_IN
    }

    /** A coding agent's ask, not Locus's own. */
    val fromAgent: Boolean get() = this is AgentPermission || this is AgentQuestion || this is AgentSignIn

    /** Its notification never sounds: a parked approval, posted again quietly after a restart. */
    val quiet: Boolean get() = this is Approval && parked
}

/** What one agent chat asks of the user now, from its session's state ([dev.locus.core.data.acp.ExternalAgents.asks]). */
data class AgentAsks(
    val agent: String,
    val permissions: List<ExternalPermission> = emptyList(),
    val questions: List<ExternalQuestion> = emptyList(),
    /** Signed out with a message waiting to go once the user signs in. */
    val signIn: Boolean = false,
) {
    val any: Boolean get() = permissions.isNotEmpty() || questions.any { it.waiting } || signIn
}

/** Something on the list, and when Locus first saw it (they carry no time of their own), for the order. */
data class AttentionItem(
    val attention: Attention,
    val since: Long,
    /** Its chat is muted ([dev.locus.core.model.AppSettings.mutedChats]): its notification comes without a sound. */
    val muted: Boolean = false,
) {
    val key: String get() = attention.key
    val chatId: String get() = attention.chatId

    /** Its notification never sounds or pops up. */
    val quiet: Boolean get() = muted || attention.quiet
}

/**
 * Everything waiting now, from Locus's run states and the agent chats' asks. Scheduled runs never wait for anyone
 * (they're read-only). A helper's question lands in its parent chat. [handOvers]: the chats whose browser waits for the
 * user ([dev.locus.core.data.browser.chatHandOvers]). Pure.
 */
fun attentionOf(states: Map<String, RunState>, agents: Map<String, AgentAsks>, handOvers: Set<String> = emptySet()): List<Attention> = buildList {
    for ((chatId, s) in states) {
        if (s.scheduled) continue
        s.approvals.forEach { add(Attention.Approval(it, parked = it.key == s.parked?.request?.key)) }
        s.questions.forEach { add(Attention.Question(it)) }
        s.budgetPause?.let { add(Attention.Budget(chatId, it)) }
    }
    for ((chatId, a) in agents) {
        a.permissions.forEach { add(Attention.AgentPermission(chatId, a.agent, it)) }
        a.questions.filter { it.waiting }.forEach { add(Attention.AgentQuestion(chatId, a.agent, it)) }
        if (a.signIn) add(Attention.AgentSignIn(chatId, a.agent))
    }
    handOvers.forEach { add(Attention.HandOver(it)) }
}.distinctBy { it.key }

/**
 * The list after [now] is seen at [at]: an item already there keeps its time, a new one gets [at], one no longer
 * waiting leaves. Oldest first, ties by key, so the order never flickers. Pure.
 */
fun trackAttention(previous: List<AttentionItem>, now: List<Attention>, at: Long): List<AttentionItem> {
    val since = previous.associate { it.key to it.since }
    return now.map { AttentionItem(it, since[it.key] ?: at) }.sortedWith(compareBy<AttentionItem> { it.since }.thenBy { it.key })
}
