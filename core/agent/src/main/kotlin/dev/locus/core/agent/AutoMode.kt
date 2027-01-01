package dev.locus.core.agent

import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.model.Message
import dev.locus.core.model.ReviewAudit
import dev.locus.core.model.ToolCapability
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * Auto ([dev.locus.core.model.ReviewerMode.AUTO], docs/design/auto-mode.md): the agent works without calling the user.
 * What only looks, or only changes things on this phone that can be undone, runs at once; the rest is checked by the
 * reviewer, which lets ordinary work run and blocks what would do real harm. A block never waits for anyone: the agent
 * gets the reason and carries on, and the chat keeps the step with "Run anyway".
 */
object AutoMode {
    private val COMMANDS = setOf("run_command", "linux_service_start")

    /** How many of the agent's latest calls the reviewer is told of, and how much of each. */
    private const val EARLIER = 12
    private const val EARLIER_CHARS = 240

    /**
     * Whether the reviewer looks at this call before it runs. [asks]: something other than the tool's setting made it
     * ask (a confirmation of its own, outside content, a connected folder). [remote]: it runs on a machine of the user's,
     * where nothing is the phone's own: every command and every change is looked at.
     */
    internal suspend fun checks(tool: Tool, args: JsonObject, asks: Boolean, remote: Boolean): Boolean {
        val name = tool.spec.name
        return when {
            asks -> true
            name in COMMANDS -> remote || args.str("command")?.let(AutoCommand::plain) != true
            tool.isObservation(args) -> false
            else -> remote || ToolCapability.of(name) == ToolCapability.OUTWARD
        }
    }

    /** The agent's latest calls before [callId], oldest first, for [ReviewContext.earlier]: names and arguments, never results. */
    fun earlier(transcript: List<Message>, callId: String, scrub: (String) -> String): List<String> =
        earlier(transcript.asReversed().asSequence().flatMap { it.toolCalls.asReversed() }.filter { it.id != callId }.map { it.name to it.argumentsJson }, scrub)

    /** The same for [calls], latest first: each one's name and what it was called with, [scrub]bed before the cut. */
    fun earlier(calls: Sequence<Pair<String, String>>, scrub: (String) -> String): List<String> =
        calls.take(EARLIER).map { (name, args) -> "$name ${scrub(args).replace(Regex("\\s+"), " ").take(EARLIER_CHARS)}" }.toList().asReversed()
}

/**
 * The reviewer of one run in Auto: its verdicts, and what happens when there is none. [asksUnchecked]: without a verdict
 * the user is asked instead of the step being left out (a coding agent's own question, which only waits for an answer).
 */
class AutoReview(private val setup: ReviewerSetup, private val clock: () -> Long, private val asksUnchecked: Boolean = false) {
    private var inARow = 0
    private var inRun = 0

    suspend fun check(ctx: ReviewContext): Checked {
        val startedAt = clock()
        // A timeout, an empty answer and a passing error count alike: asked once more, then the step is left out.
        val first = ask(ctx)
        val answer = if (first.getOrNull() == null && !lasting(first.exceptionOrNull())) again(ctx, failed = first.isFailure) else first
        val verdict = answer.getOrNull()
        val failure = answer.exceptionOrNull()
        val tookMs = clock() - startedAt
        return when {
            verdict != null -> judged(verdict, tookMs)
            failure != null && (asksUnchecked || lasting(failure)) -> usersWithout(ReviewerTrouble.of(failure), failure, tookMs)
            asksUnchecked -> usersWithout(ReviewerTrouble.timedOut(setup.timeoutMs), null, tookMs)
            else -> blocked(UNCHECKED, unavailable(failure, tookMs))
        }
    }

    /** The second try; after an error a moment later, since a rate limit or a lost connection rarely passes at once. */
    private suspend fun again(ctx: ReviewContext, failed: Boolean): Result<ReviewVerdict?> {
        if (failed) delay(PAUSE_MS)
        return ask(ctx)
    }

    private suspend fun ask(ctx: ReviewContext): Result<ReviewVerdict?> =
        runCatchingCancellable { withTimeoutOrNull(setup.timeoutMs) { setup.reviewer.review(ctx) } }

    private fun unavailable(e: Throwable?, tookMs: Long) =
        ReviewAudit(fallback = "unavailable: ${(e?.let { it.message ?: it::class.simpleName } ?: "no answer in time").take(WHY_CHARS)}", latencyMs = tookMs)

    @Synchronized
    private fun judged(verdict: ReviewVerdict, tookMs: Long): Checked {
        val audit = ReviewAudit(
            model = verdict.model,
            verdict = verdict.verdict.name.lowercase(),
            reason = verdict.reason,
            latencyMs = verdict.latencyMs.takeIf { it > 0 } ?: tookMs,
            inputTokens = verdict.usage?.input ?: 0,
            outputTokens = verdict.usage?.output ?: 0,
        )
        if (verdict.verdict == Verdict.DENY) return blocked(verdict.reason, audit)
        inARow = 0
        // Only a payment comes back as "ask" ([ReviewerPrompt.AUTO]).
        return if (verdict.verdict == Verdict.ALLOW) Checked(ReviewAction.RUN, verdict.reason, audit) else Checked(ReviewAction.ASK, "Reviewer: ${verdict.reason}", audit)
    }

    /**
     * A step left out. An agent that is blocked again and again is stuck, and only then is the user asked: after
     * [STUCK_IN_A_ROW] in a row, or [STUCK_IN_RUN] in one run.
     */
    @Synchronized
    private fun blocked(reason: String, audit: ReviewAudit): Checked {
        inARow++
        inRun++
        val stuck = inARow > STUCK_IN_A_ROW || inRun > STUCK_IN_RUN
        return if (stuck) Checked(ReviewAction.ASK, "Reviewer would block this: $reason", audit.copy(fallback = "breaker")) else Checked(ReviewAction.BLOCK, reason, audit)
    }

    /** The user is asked, with why there is no verdict and how to fix it: a wrong key, an empty account, a model that's gone or none at all. */
    private fun usersWithout(shown: Pair<String, ReviewerFix?>, e: Throwable?, tookMs: Long) =
        Checked(ReviewAction.ASK, shown.first, unavailable(e, tookMs), shown.second)

    private fun lasting(e: Throwable?) = e is ReviewerNotRunning || (e is LlmException && (e.kind in LASTING || (e.kind == LlmFailure.OTHER && e.httpStatus != null)))

    companion object {
        private const val STUCK_IN_A_ROW = 8
        private const val STUCK_IN_RUN = 25
        private const val WHY_CHARS = 120
        private const val PAUSE_MS = 1_500L
        private val LASTING = setOf(LlmFailure.AUTH, LlmFailure.QUOTA)

        /** Shown on the blocked step, and told to the agent, when the reviewer gave no verdict. */
        const val UNCHECKED = "the check didn't answer, so this wasn't run"

        /** What the agent reads for a blocked call. */
        fun refusal(reason: String) = "Blocked by the safety reviewer: $reason. The user isn't watching, so don't wait for them and don't try to get " +
            "around this. Take another route, or leave this step out, finish the rest, and say at the end what was left out and why."
    }
}
