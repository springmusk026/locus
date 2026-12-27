package dev.locus.core.data.tasks.random

import dev.locus.core.agent.Proposals
import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome

/** A task as the user knows it. [last] is the chat of its last result, [unread] whether that waits in Needs you. */
internal class ModelTask(val id: String, var name: String, var keep: Int, var mode: TaskNotify) {
    var enabled = true
    var last: String? = null
    var unread = false
}

/** A chat that exists: [task]'s run made it (null: the user did). [words] are what only this chat says. */
internal class ModelChat(val id: String, val task: String?) {
    /** The user sent in it, pinned, renamed or locked it: it is theirs from then on. */
    var mine = task == null
    var drafted = false
    var locked = false
    var title: String? = null
    val words = mutableSetOf<String>()
}

/** A proposal Needs you shows, made at [made]. */
internal class ModelProposal(val id: String, val chat: String, val task: String, val path: String?, val made: Long) {
    var failed = false

    fun expired(now: Long) = now >= made + Proposals.EXPIRY_MS

    fun waits(now: Long) = !failed && !expired(now)
}

/**
 * What the lists must get to: a rule can't break where its case never comes up. `RandomActionsTest` checks that the lists a
 * pull request runs reach each of these.
 */
internal enum class Reached {
    RUN_CUT_OFF, RUN_TURNED_OFF, RUN_TAKEN_OVER, RUNNING_CHAT_DELETED, CHATS_CLEANED_UP,
    SAME_FILE_AGAIN, PROPOSAL_EXPIRED, EXPIRED_ONE_DISMISSED, OLD_PROPOSAL_GONE, CARD_EXPIRED,
    NEWS_IN_LOCKED_CHAT, ASKED_IN_LOCKED_CHAT, CHAT_WITH_CARD_LOCKED, CHAT_WITH_RESULT_LOCKED, CHAT_WITH_PROPOSAL_LOCKED, UNLOCKED,
}

/** How a run ended. */
internal data class RunSeen(val outcome: TaskRunOutcome, val noNews: Boolean)

/**
 * What must be on the phone after some actions, worked out from the design docs alone: docs/design/scheduled-runs.md
 * ("Run chats", "Notify"), needs-you.md ("Proposals"), approvals-waiting.md ("Parked approvals") and app-lock.md.
 */
internal class RandomModel {
    val tasks = LinkedHashMap<String, ModelTask>()

    /** Oldest first. */
    val chats = LinkedHashMap<String, ModelChat>()
    val proposals = LinkedHashMap<String, ModelProposal>()

    /** Each chat an approval card waits in, with when it was asked. */
    val cards = LinkedHashMap<String, Long>()

    /** The files approved proposals wrote. */
    val files = mutableSetOf<String>()

    /** The chat of the run that is going on now. */
    var running: String? = null

    val reached = mutableSetOf<Reached>()

    /** How a run of [task] ended that got [answer]: null when it was stopped. */
    fun seen(task: ModelTask, answer: Answer?) = when {
        answer == null -> RunSeen(TaskRunOutcome.STOPPED, noNews = false)
        answer.says == Says.REFUSED -> RunSeen(TaskRunOutcome.FAILED, noNews = false)
        else -> RunSeen(TaskRunOutcome.DONE, noNews = answer.says == Says.NO_NEWS && task.mode == TaskNotify.NEWS)
    }

    /** A run of [task] ended in [chat]. One without news is read at once and never takes the place of an unread result. */
    fun ended(task: ModelTask, chat: String, seen: RunSeen) {
        if (seen.noNews && task.unread) return
        task.last = chat
        task.unread = !seen.noNews
    }

    /** [chat] is deleted, with its proposals and its approval. */
    fun remove(chat: String) {
        chats.remove(chat)
        cards.remove(chat)
        proposals.values.removeAll { it.chat == chat }
    }

    /**
     * The clean-up after a run of [task]: its newest untouched run chats stay, as many as it keeps, and the older ones go.
     * What the user touched, and what waits for them, stays and isn't counted; a last result and a running chat stay too.
     */
    fun cleanUp(task: ModelTask) {
        if (task.keep == 0) return
        val counted = chats.values.filter { it.task == task.id && !it.mine && !it.drafted && !waits(it.id) }.reversed()
        val lasts = tasks.values.mapNotNull { it.last }
        counted.drop(task.keep).filter { it.id != running && it.id !in lasts }.forEach {
            remove(it.id)
            reached += Reached.CHATS_CLEANED_UP
        }
    }

    private fun waits(chat: String) = chat in cards || proposals.values.any { it.chat == chat }

    /** The clock reached [now]: a card nobody answered in 7 days is no longer waiting. */
    fun clock(now: Long) {
        if (cards.values.removeAll { now - it >= Proposals.EXPIRY_MS }) reached += Reached.CARD_EXPIRED
        if (proposals.values.any { it.expired(now) }) reached += Reached.PROPOSAL_EXPIRED
    }

    /** What startup drops: proposals made more than 30 days before [now]. */
    fun startup(now: Long) {
        if (proposals.values.removeAll { now - it.made > KEEP_PROPOSALS_MS }) reached += Reached.OLD_PROPOSAL_GONE
    }

    private companion object {
        const val KEEP_PROPOSALS_MS = 30L * 24 * 60 * 60 * 1000
    }
}
