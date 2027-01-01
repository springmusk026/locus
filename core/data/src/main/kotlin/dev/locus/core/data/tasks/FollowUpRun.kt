package dev.locus.core.data.tasks

import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.BackgroundRun
import dev.locus.core.data.needsyou.ProposalOrigin
import dev.locus.core.data.needsyou.ProposalRepository
import dev.locus.core.data.outbox.OutboxPolicy
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.FollowUp
import dev.locus.core.model.FollowUpState
import dev.locus.core.model.FollowUps
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import javax.inject.Inject

/** What a follow-up's run has to say: a result for the user in chat [conversationId]. */
data class FollowUpResult(val conversationId: String, val outcome: TaskRunOutcome, val text: String, val proposed: Boolean)

/**
 * Runs a follow-up in its own chat under the rules of a scheduled run (docs/design/scheduled-runs.md, "Follow-ups"):
 * read-only, at most [ScheduledRun.RUN_BUDGET], its outward calls as proposals, and never sent twice. Its message
 * holds none of the user's words. Nothing is told when it found nothing new.
 */
class FollowUpRun internal constructor(
    private val plans: FollowUpPlans,
    private val conversations: ConversationRepository,
    private val proposals: ProposalRepository,
    private val runner: suspend (String, List<String>, List<String>, ProposalOrigin) -> BackgroundRun,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
) {
    @Inject constructor(plans: FollowUpPlans, conversations: ConversationRepository, proposals: ProposalRepository, runner: AgentRunner) : this(
        plans,
        conversations,
        proposals,
        { chat, notes, results, origin -> runner.runInBackground(chat, "", notes, origin, results) },
        System::currentTimeMillis,
        ZoneId::systemDefault,
    )

    /** Runs follow-up [id] if it is due, or puts it off (always with [hot]); what to tell the user, or null for nothing. */
    suspend fun run(id: String, hot: Boolean = false): FollowUpResult? {
        val f = plans.now.list.firstOrNull { it.id == id && it.open }
        val title = f?.let { conversations.get(it.conversationId)?.title }
        return when {
            f == null -> null
            title == null -> null.also { plans.forget(listOf(f.conversationId)) }
            // Still marked as running: an earlier try of this work was stopped after its message went out, which is never sent again.
            !f.waiting -> ended(f, FollowUpState.FAILED, FollowUpResult(f.conversationId, TaskRunOutcome.STOPPED, STOPPED_EARLY, proposed = false))
            else -> start(f, title, hot)
        }
    }

    private suspend fun start(f: FollowUp, title: String, hot: Boolean): FollowUpResult? {
        val now = clock()
        val wait = OutboxPolicy.quietUntil(FollowUps.QUIET, now, zone())?.let { it - now } ?: AGAIN_MS.takeIf { hot }
        return when {
            now > f.at + LATE_MS -> null.also { plans.move(f.id, from = FollowUpState.WAITING, to = FollowUpState.MISSED) }
            wait != null -> null.also { plans.putOff(f.id, wait) }
            !isStillInChat(f) -> null.also { skip(f, now) }
            // Only one that still waits: the user may have cancelled it a moment ago.
            plans.move(f.id, from = FollowUpState.WAITING, to = FollowUpState.RUNNING) == null -> null
            else -> send(f, title)
        }
    }

    /** Whether the call that set [f] is on the branch the chat is on: after a rewind, an edit or a switch its check belongs to another talk. */
    private suspend fun isStillInChat(f: FollowUp) = FollowUps.isSetIn(conversations.history(f.conversationId), f.id)

    /** [f]'s call isn't there: skipped, unless it was set a moment ago and the step that set it is still being stored. */
    private fun skip(f: FollowUp, now: Long) {
        if (now < f.createdAt + AGAIN_MS) plans.putOff(f.id, AGAIN_MS) else plans.move(f.id, from = FollowUpState.WAITING, to = FollowUpState.SKIPPED)
    }

    private suspend fun send(f: FollowUp, title: String): FollowUpResult? {
        val startedAt = clock()
        val note = FollowUps.note("$UNATTENDED_RULES ${ScheduledRun.NO_NEWS_INSTRUCTION}")
        val run = withTimeoutOrNull(ScheduledRun.RUN_BUDGET) { runner(f.conversationId, listOf(note), listOf(FollowUps.checkPart(f)), ProposalOrigin(null, title)) }
        return when {
            run?.busy == true -> {
                plans.move(f.id, from = FollowUpState.RUNNING, to = FollowUpState.WAITING)
                plans.putOff(f.id, AGAIN_MS)
                null
            }
            // The user took the chat over, so they are in it: nothing to tell.
            run?.takenOver == true -> null.also { plans.move(f.id, from = FollowUpState.RUNNING, to = FollowUpState.DONE) }
            else -> result(f, run, startedAt)
        }
    }

    private suspend fun result(f: FollowUp, run: BackgroundRun?, startedAt: Long): FollowUpResult? {
        val (outcome, text) = outcomeOf(run, ScheduledRun.RUN_BUDGET)
        val reply = if (outcome == TaskRunOutcome.DONE) NoNews.parse(text) else NoNews.Reply(noNews = false, text = text)
        // One that proposed something is never "no news"; when that can't be read, it counts as having proposed.
        val proposed = runCatchingCancellable { proposals.proposedIn(f.conversationId, startedAt) }.getOrDefault(reply.noNews)
        val state = when {
            outcome != TaskRunOutcome.DONE -> FollowUpState.FAILED
            reply.noNews && !proposed -> FollowUpState.NO_NEWS
            else -> FollowUpState.DONE
        }
        return ended(f, state, FollowUpResult(f.conversationId, outcome, reply.text, proposed))
    }

    /** Nothing is told when the plan is gone by now (its chat was deleted while it ran). */
    private fun ended(f: FollowUp, state: FollowUpState, result: FollowUpResult): FollowUpResult? {
        val ended = plans.move(f.id, from = FollowUpState.RUNNING, to = state) != null
        return result.takeIf { ended && state != FollowUpState.NO_NEWS }
    }

    private companion object {
        /** A phone that was off this long past the time doesn't run it any more. */
        const val LATE_MS = 24L * 60 * 60 * 1000

        /** When the chat is busy or the phone hot. */
        const val AGAIN_MS = 15L * 60 * 1000
        const val STOPPED_EARLY = "Stopped: Locus was closed before the follow-up finished. The chat has what it found so far."
    }
}
