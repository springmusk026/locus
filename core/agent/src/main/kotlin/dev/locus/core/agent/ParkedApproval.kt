package dev.locus.core.agent

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role

/**
 * Thrown by an [ApprovalGate] that stops waiting for the user: the run parks on [request] instead of taking
 * silence for a denial (docs/design/approvals-waiting.md, "Parked approvals"). [AgentLoop] ends the run with
 * [Outcome.Parked]; the call stays unanswered in the transcript until the user's answer resumes the run.
 * Never a [kotlinx.coroutines.CancellationException]: nothing is cancelled, and no result is written for it.
 */
class ApprovalParked(val request: ApprovalRequest) : Exception("Parked: waiting for the user's approval")

/**
 * Where a parked run stopped: the assistant message whose calls were being run ([assistantId]), the results of
 * the calls before the parked one ([done], in call order), the parked call's request as its card showed it, and
 * which calls of the message were rebuilt by an adapter ([repaired], so they still ask after a resume). Everything
 * the loop needs to go on from exactly there, with nothing in the transcript changed.
 */
data class ParkedStep(
    val assistantId: String,
    val request: ApprovalRequest,
    val done: List<Part.ToolResult>,
    val repaired: Set<String> = emptySet(),
) {
    val callId: String get() = request.callId
}

/** The user's answer to a [ParkedStep], to resume the run with ([AgentLoop.run]). */
data class ParkedAnswer(val step: ParkedStep, val reply: ApprovalReply)

/** Words and checks for parked approvals, kept out of [AgentLoop] so they can be tested on their own. */
object ParkedApprovals {
    /** What a call reads when its parked approval ran out (after [Outcome.Parked], [EXPIRY_DAYS] days unanswered). */
    const val EXPIRED = "Not run: nobody answered the approval within 7 days, so it expired. Ask the user before trying again."

    /** What a parked call reads when the user dismissed it without answering. */
    const val DISMISSED = "Not run: the user dismissed this approval without answering. Ask them how they would like to proceed."

    /** What the calls after a parked one read when it ends without running (dismissed, expired). */
    const val NOT_REACHED = "Not run: it came after a call that waited for the user's approval and didn't run."

    /** How long a parked approval waits before it expires ([EXPIRED] says so in words). */
    const val EXPIRY_DAYS = 7

    /** A resumed call whose checks now ask for more than the card the user approved ([AgentLoop]'s resume). */
    const val ASKS_MORE = "Not run: the user approved this call while it waited, but by the time it could run its checks asked for more " +
        "than the card they approved (a setting or the chat changed). Call it again if it's still needed, so the user sees the current card."

    /**
     * The stored answer for [now], the request the resumed call builds against today's settings, when it asks no
     * more than [parked], the card the user answered: the same tool and arguments, no reason to ask that the card
     * didn't have, no reviewer note it didn't show, and no other machine than it named. Null otherwise: the user is asked again, with the new card.
     * A "Don't ask again" or site choice only stands when [now] offers the same one; else it's a plain Allow.
     * Only for an allowing [reply]: a denial never runs the checks ([AgentLoop]).
     */
    fun replyFor(parked: ApprovalRequest, now: ApprovalRequest, reply: ApprovalReply): ApprovalReply? =
        ApprovalReply(scopeOf(parked, now, reply.answer)).takeIf { reply.answer.allowed && asksNoMore(parked, now) }

    /** Same call, same tool and arguments, no flag the card didn't have (unknown flags never match), no new reviewer note. */
    private fun asksNoMore(parked: ApprovalRequest, now: ApprovalRequest): Boolean {
        val before = parked.flags
        val after = now.flags
        val sameCall = parked.callId == now.callId && parked.toolName == now.toolName && parked.argumentsJson == now.argumentsJson
        val sameFlags = before != null && after != null && before.containsAll(after)
        // A card that named no machine claimed none.
        val samePlace = parked.place == null || parked.place.machine == now.place?.machine
        return sameCall && sameFlags && samePlace && (now.reviewerNote == null || now.reviewerNote == parked.reviewerNote)
    }

    /** "Don't ask again" or a site for the task only where [now] offers the same one; else a plain Allow. */
    private fun scopeOf(parked: ApprovalRequest, now: ApprovalRequest, answer: ApprovalAnswer): ApprovalAnswer = when (answer) {
        ApprovalAnswer.ALLOW_FOR_CHAT, ApprovalAnswer.ALLOW_ALWAYS ->
            answer.takeIf { now.remember != null && now.remember == parked.remember } ?: ApprovalAnswer.ALLOW
        ApprovalAnswer.ALLOW_SITE_FOR_TASK ->
            answer.takeIf { now.siteForTask != null && now.siteForTask == parked.siteForTask } ?: ApprovalAnswer.ALLOW
        else -> answer
    }

    /**
     * The message that closes [step] without running anything (dismissed or expired): [done]'s results, the parked
     * call answered with [reason], and every call after it as not reached. Null when [history] no longer holds the
     * step's message, or its calls were answered already.
     */
    fun closing(step: ParkedStep, history: List<Message>, reason: String, id: String, now: Long): Message? {
        val answered = history.flatMap { it.toolResults }.mapTo(HashSet()) { it.callId }
        val assistant = history.lastOrNull { it.id == step.assistantId }?.takeIf { m -> m.toolCalls.none { it.id in answered } } ?: return null
        val done = step.done.associateBy { it.callId }
        val results = assistant.toolCalls.map { call ->
            done[call.id] ?: Part.ToolResult(call.id, call.name, if (call.id == step.callId) reason else NOT_REACHED, isError = true)
        }
        return Message(id, assistant.conversationId, Role.TOOL, results, now)
    }

    /**
     * Whether [history] still ends where [step] parked: its last message (summaries aside) is the step's assistant
     * message, which holds the parked call, and none of its calls has a result. Anything else (the chat was rewound,
     * edited or answered meanwhile) means the park can't resume.
     */
    fun stillParked(step: ParkedStep, history: List<Message>): Boolean {
        val last = history.lastOrNull { m -> m.parts.none { it is Part.Checkpoint } }
        return last != null && last.id == step.assistantId && last.role == Role.ASSISTANT && last.toolCalls.any { it.id == step.callId }
    }
}
