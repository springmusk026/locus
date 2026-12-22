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
 *
 * Each request reports its usage once, so several reports in one attempt are several requests: a key pool that moved
 * to its next key after the first one failed (core/llm `KeyPool`). Each is counted, including when the attempt then
 * completes ([abandoned]). A [ChatEvent.UsageSoFar.final] report is the same request's whole bill (a finished reply the
 * adapter discarded): it replaces that request's report and is counted as it is.
 */
internal class AttemptSpend {
    private val reports = mutableListOf<TokenUsage>()
    private var started = false
    private var chars = 0

    /** Whether the last report is a request's final bill, not raised to what streamed. */
    private var lastFinal = false

    fun seen(event: ChatEvent) {
        when (event) {
            is ChatEvent.UsageSoFar -> report(event)
            is ChatEvent.TextDelta -> started(event.text.length)
            is ChatEvent.ReasoningDelta -> started(event.text.length)
            is ChatEvent.ToolCallStarted -> started(event.name.length)
            is ChatEvent.Completed, ChatEvent.StrictOff -> Unit
        }
    }

    private fun report(event: ChatEvent.UsageSoFar) {
        if (event.final && reports.isNotEmpty() && !lastFinal) reports[reports.lastIndex] = event.usage else reports += event.usage
        lastFinal = event.final
    }

    private fun started(length: Int) {
        started = true
        chars += length
    }

    /**
     * What the failed attempt at [request] was billed, one entry per request; empty when the provider never started
     * answering it. The last request's output is at least what streamed from it, unless its final bill came.
     */
    fun billed(request: ChatRequest): List<TokenUsage> {
        val estimate = UsageEstimate.of(request, chars)
        val last = reports.lastOrNull() ?: return if (started) listOf(estimate) else emptyList()
        return abandoned() + if (lastFinal) last else last.copy(output = maxOf(last.output, estimate.output))
    }

    /** Requests of an attempt that were billed but gave way to a later one (a completed turn reports its own usage). */
    fun abandoned(): List<TokenUsage> = reports.dropLast(1)
}
