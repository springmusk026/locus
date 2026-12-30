package dev.locus.core.data.widget

import dev.locus.core.data.attention.Attention
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.ProposalState
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.model.AppLockSettings

/**
 * What a Needs you widget row says about itself, as data the widget words in the app's language
 * (docs/design/needs-you.md, "The widget"). Locus's own phrases only, never what a model or a tool wrote.
 */
enum class NeedsYouKind {
    /** "Needs your approval": a Locus approval, or a coding agent's permission or plan. */
    APPROVAL,

    /** "Asks you a question": `ask_user`, or a coding agent's question. */
    QUESTION,

    /** "Paused at its budget". */
    BUDGET,

    /** "Needs you to sign in": a coding agent waiting for a sign-in. */
    SIGN_IN,

    /** "Needs you in the browser": Locus's agent handed its browser over. */
    BROWSER,

    /** "Waiting for you": any of the above from a locked chat, which doesn't say which. */
    WAITING,

    /** "Proposed an action": a scheduled or triggered run's proposal, approved on its card in Locus. */
    PROPOSAL,

    /** "New result": a scheduled or triggered run's result not read yet. */
    RESULT,
}

/**
 * One row: its [kind], the chat's or task's [title] (cleaned; null when there's none to show), whether it's a
 * [locked] chat's (then the title is always null) and the chat a tap opens ([chatId]; null opens Needs you,
 * where a proposal's Approve is).
 */
data class NeedsYouWidgetItem(val kind: NeedsYouKind, val title: String?, val locked: Boolean, val chatId: String?)

/** The Needs you widget's states. */
sealed interface NeedsYouWidgetModel {
    /** The feed or the lock's settings aren't read yet: nothing is shown before it could be hidden. */
    data object Loading : NeedsYouWidgetModel

    /** Reading the feed failed; it's tried again. */
    data object Failed : NeedsYouWidgetModel

    /**
     * [asks] things wait for an answer (what waits in a chat, and proposals that can still be approved) and [results] are
     * there to read: only the first need the user. The first few of both are [items]. [hidden] with Lock Locus on: only
     * the counts, no rows. A [count] of 0 is "Nothing needs you".
     */
    data class Shown(val asks: Int, val items: List<NeedsYouWidgetItem> = emptyList(), val hidden: Boolean = false, val results: Int = 0) : NeedsYouWidgetModel {
        val count: Int get() = asks + results
    }
}

/** At most this many rows, however tall the widget. */
const val NEEDS_YOU_WIDGET_ITEMS = 3

/**
 * The widget's model from Needs you's [feed]. Pure, so the choice, order and redaction are tested on the JVM.
 *
 * - The counts add up to Needs you's own ([NeedsYouFeed.count]), results apart from what asks; rows are taken in its
 *   order: what's waiting in a chat, then proposals that can still be approved, then unread results.
 * - Outside Locus a locked chat is never named, unlocked session or not ([lock]'s locked chats, as the
 *   notifications and shortcuts treat them): its row is "Locked chat" with its state and nothing else.
 * - With Lock Locus on, only the count ([NeedsYouWidgetModel.Shown.hidden]).
 * - A title is the user's or a model's words, so it goes through [WidgetText.clean] with [scrub] (the vault's
 *   values and credential patterns); with no [scrub] (the vault couldn't be read) no title is shown.
 */
fun needsYouWidgetModel(
    feed: NeedsYouFeed,
    lock: AppLockSettings,
    scrub: ((String) -> String)?,
    max: Int = NEEDS_YOU_WIDGET_ITEMS,
): NeedsYouWidgetModel.Shown {
    val asks = feed.count - feed.results.size
    if (lock.enabled) return NeedsYouWidgetModel.Shown(asks, hidden = true, results = feed.results.size)
    fun locked(chatId: String) = chatId in lock.lockedChats
    fun title(text: String): String? = scrub?.let { WidgetText.clean(text, it, WidgetText.TITLE_MAX) }?.ifEmpty { null }
    val waiting = feed.waiting.asSequence().map { w ->
        val hide = locked(w.chatId)
        NeedsYouWidgetItem(if (hide) NeedsYouKind.WAITING else kindOf(w), if (hide) null else title(w.chatTitle), hide, w.chatId)
    }
    val proposals = feed.proposals.asSequence().filter { it.state == ProposalState.WAITING }.map { p ->
        val hide = locked(p.proposal.conversationId)
        NeedsYouWidgetItem(NeedsYouKind.PROPOSAL, if (hide) null else title(p.proposal.source), hide, chatId = null)
    }
    val results = feed.results.asSequence().map { r ->
        val hide = locked(r.chatId)
        NeedsYouWidgetItem(NeedsYouKind.RESULT, if (hide) null else title(r.title), hide, r.chatId)
    }
    return NeedsYouWidgetModel.Shown(asks, (waiting + proposals + results).take(max.coerceAtLeast(0)).toList(), results = feed.results.size)
}

private fun kindOf(w: Waiting): NeedsYouKind = when (w) {
    is Waiting.Approval -> NeedsYouKind.APPROVAL
    is Waiting.Question -> NeedsYouKind.QUESTION
    is Waiting.Budget -> NeedsYouKind.BUDGET
    is Waiting.Browser -> NeedsYouKind.BROWSER
    is Waiting.Agent -> when (w.ask) {
        is Attention.AgentSignIn -> NeedsYouKind.SIGN_IN
        is Attention.AgentQuestion, is Attention.Question -> NeedsYouKind.QUESTION
        is Attention.Budget -> NeedsYouKind.BUDGET
        else -> NeedsYouKind.APPROVAL
    }
}
