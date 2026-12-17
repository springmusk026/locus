package dev.locus.core.agent

import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.TokenUsage

/**
 * What one attempt at a model turn has cost so far, for when it fails before completing (#529). Providers bill a
 * request once they start answering it, so a stream that drops, stalls or errors partway is paid for although no turn
 * reports it, and a step retried on flaky mobile data could spend several times what the budget saw.
 *
 * Counted only once the provider started answering: it reported usage ([ChatEvent.UsageSoFar], Anthropic's whole
 * input at `message_start`), or text, reasoning or a call streamed. A refusal before that (a 429, a 5xx) isn't billed.
 * Without a usage report the input is estimated from the request and the output from what streamed ([UsageEstimate]).
 */
internal class AttemptSpend {
    private var reported: TokenUsage? = null
    private var started = false
    private var chars = 0

    fun seen(event: ChatEvent) {
        when (event) {
            is ChatEvent.UsageSoFar -> reported = event.usage
            is ChatEvent.TextDelta -> started(event.text.length)
            is ChatEvent.ReasoningDelta -> started(event.text.length)
            is ChatEvent.ToolCallStarted -> started(event.name.length)
            is ChatEvent.Completed, ChatEvent.StrictOff -> Unit
        }
    }

    private fun started(length: Int) {
        started = true
        chars += length
    }

    /** What the failed attempt at [request] was billed, or null when the provider never started answering it. */
    fun billed(request: ChatRequest): TokenUsage? {
        val output = UsageEstimate.of(request, chars).output
        reported?.let { return if (it.output >= output) it else it.copy(output = output) }
        return if (started) UsageEstimate.of(request, chars) else null
    }
}
