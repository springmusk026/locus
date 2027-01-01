package dev.locus.core.data.agent

import dev.locus.core.agent.Billed
import dev.locus.core.agent.BilledReply
import dev.locus.core.agent.ReviewVerdict
import dev.locus.core.agent.ReviewerPrompt
import dev.locus.core.agent.ReviewerUnavailable
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.ToolReviewer
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.valuesOrThrow
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.UsageSource
import dev.locus.core.model.runCatchingCancellable
import dev.locus.core.data.repository.UsageLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The AI safety reviewer on the helper model the user chose (Settings → Extras), or the chat's own model when
 * none is chosen ("Automatic" doesn't apply here). Each review is one short request with a fixed system prompt and no tools,
 * separate from the agent's conversation. On-device models are never used: they are too slow to sit
 * in front of every action.
 */
@Singleton
class ReviewerModel @Inject constructor(
    private val access: ProviderAccess,
    private val helper: HelperModel,
    private val usage: UsageLog,
    private val vault: SecretStore,
) {
    /**
     * A reviewer for a chat on [chatProvider], or null when no usable model is set up. Each review's
     * tokens go to the task's budget ([dev.locus.core.agent.ReviewContext.spent]) and are recorded for [conversationId] (helpers inherit the reviewer, so theirs count there too).
     */
    suspend fun reviewerFor(chatProvider: ProviderConfig?, conversationId: String? = null): ToolReviewer? {
        // Never the automatic pick: a cheaper model decides what runs without asking only when the user chose it.
        val provider = helper.providerFor(chatProvider, conversationId, automatic = false)
            // Thinking models spend part of the budget before answering; low effort keeps it quick.
            ?.copy(maxOutputTokens = MAX_OUTPUT_TOKENS, effort = "low")
            ?: return null
        if (access.missing(provider) != null) return null
        val model = access.chatModel(provider, conversationId = conversationId)
        return ToolReviewer { ctx ->
            val startedAt = System.currentTimeMillis()
            val message = Message(UUID.randomUUID().toString(), "reviewer", Role.USER, listOf(Part.Text(ctx.render())), startedAt)
            // The fixed reviewer prompt stays cached where caching is opt-in; on Gemini 4 a one-off writes nothing (GeminiCacheWrites).
            val request = ChatRequest(ReviewerPrompt.system(ctx), listOf(message), tools = emptyList(), oneOff = true)
            val lost = mutableListOf<Billed>()
            fun spent(bill: Billed) = ctx.spent(provider.id, bill.copy(model = bill.model ?: provider.model))
            val turn = try {
                BilledReply.read(model, request, countCancelled = true) { lost += it }.also { it.bills.forEach(::spent) }.turn
            } finally {
                // Billed without a verdict: a review that failed or ran out of time (which cancels this).
                lost.forEach(::spent)
                withContext(NonCancellable) {
                    lost.forEach { usage.record(UsageSource.REVIEWER, conversationId, provider.id, it.model ?: provider.model, it.logged, null) }
                }
            }
            withContext(NonCancellable) {
                usage.record(UsageSource.REVIEWER, conversationId, provider.id, turn.servedModel ?: provider.model, turn.usage, System.currentTimeMillis() - startedAt)
                turn.declinedAttempts.forEach { usage.record(UsageSource.REVIEWER, conversationId, provider.id, it.model, it.usage, null) }
            }
            if (turn.stopReason == StopReason.REFUSAL) throw ReviewerUnavailable("the reviewer model declined", refused = true)
            val (verdict, reason) = ReviewerPrompt.parse(turn.text) ?: throw ReviewerUnavailable("the reviewer's reply wasn't a valid verdict")
            ReviewVerdict(verdict, reason, model = provider.model, latencyMs = System.currentTimeMillis() - startedAt, usage = turn.usage)
        }
    }

    /**
     * The reviewer for a chat on [chatProvider] where review is on: [reviewerFor], or, when the chat may use none (an
     * on-device chat, #573) or no usable model is set up, [NoReviewer]: what review would have let run unasked comes to
     * the user instead (ReviewerTrouble), so review being on never lets a call run unchecked. It sends nothing anywhere.
     */
    suspend fun reviewerOrAsk(chatProvider: ProviderConfig?, conversationId: String? = null): ToolReviewer =
        reviewerFor(chatProvider, conversationId) ?: run {
            val onDevice = chatProvider?.format == dev.locus.core.model.ApiFormat.ON_DEVICE
            dev.locus.core.agent.NoReviewer(onDevice)
        }

    /** [reviewerOrAsk] for the model that [serves] the chat: once a backup took over, it reviews too, the chat's own being out of reach. */
    suspend fun reviewerOrAsk(conversationId: String, serves: () -> ProviderConfig): ToolReviewer {
        val first = serves()
        val own = reviewerOrAsk(first, conversationId)
        return if (own is dev.locus.core.agent.NoReviewer) {
            own
        } else {
            ToolReviewer { ctx ->
                val now = serves()
                (if (now.id == first.id && now.model == first.model) own else reviewerFor(now, conversationId) ?: own).review(ctx)
            }
        }
    }

    /** Takes saved keys out of what a reviewer is sent; null while they can't be read: then nothing may go to one. */
    suspend fun scrubber(): SecretScrubber? = runCatchingCancellable { SecretScrubber(vault.valuesOrThrow()) }.getOrNull()

    private companion object {
        const val MAX_OUTPUT_TOKENS = 1_024
    }
}
