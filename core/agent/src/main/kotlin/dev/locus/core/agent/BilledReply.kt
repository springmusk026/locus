package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.model.TokenUsage
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * A request read whole rather than streamed to the chat (a summary, a safety review): its [turn], and [estimate], what
 * a budget counts for it when the provider reported no usage ([UsageEstimate.reply]), else null.
 */
class BilledReply(val turn: AssistantTurn, val estimate: TokenUsage?) {
    /** The completed request's own bill, and those of the models that declined it first. */
    val bills: List<Billed>
        get() = listOfNotNull(
            estimate?.let { Billed(it, turn.servedModel, reported = null) } ?: turn.usage?.let { Billed(it, turn.servedModel) },
        ) + turn.declinedAttempts.map { Billed(it.usage, it.model) }

    companion object {
        /**
         * [request]'s reply from [model]. [billed] is told of every request that was billed without becoming the reply:
         * one that failed after the provider started answering ([AttemptSpend.billed]), and one on a key that gave way
         * to the next. With [countCancelled], a request cut short (a review out of time) is one too, from an estimate
         * when nothing had come back: the provider was already reading the prompt. The reply's own usage isn't told.
         */
        suspend fun read(model: ChatModel, request: ChatRequest, countCancelled: Boolean = false, billed: (Billed) -> Unit): BilledReply {
            val spend = AttemptSpend()
            var done: AssistantTurn? = null
            var reasoning = 0
            try {
                model.stream(request).collect { event ->
                    spend.seen(event)
                    if (event is ChatEvent.Completed) done = event.turn
                    if (event is ChatEvent.ReasoningDelta) reasoning += event.text.length
                }
                val turn = done ?: throw LlmException("The stream ended without a response.", retryable = true)
                spend.abandoned(request).forEach(billed)
                return BilledReply(turn, UsageEstimate.reply(request, turn, reasoning))
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // The same exception goes on, after what the request was billed.
                when (e) {
                    is CancellationException -> if (countCancelled) cutShort(spend, request, done, reasoning).forEach(billed)
                    is LlmException, is IOException -> spend.billed(request).forEach(billed)
                }
                throw e
            }
        }

        /** What a cancelled [request] was billed: the reply's own usage if it had just come ([done]), else as a failed one's. */
        private fun cutShort(spend: AttemptSpend, request: ChatRequest, done: AssistantTurn?, reasoning: Int): List<Billed> =
            if (done != null) spend.abandoned(request) + BilledReply(done, UsageEstimate.reply(request, done, reasoning)).bills
            else spend.billed(request).ifEmpty { listOf(Billed(UsageEstimate.of(request, 0), reported = null)) }
    }
}

/**
 * Bills collected on one coroutine and taken, once each, on another (a summary written in the background). [sentAt]:
 * when the request's last attempt was sent, which is the time its reply is priced at.
 */
internal class BillTray(@Volatile var sentAt: Long) {
    private val bills = mutableListOf<Billed>()

    fun add(bill: Billed) = synchronized(bills) { bills += bill }

    /** What was collected since the last call. */
    fun drain(): List<Billed> = synchronized(bills) { bills.toList().also { bills.clear() } }
}
