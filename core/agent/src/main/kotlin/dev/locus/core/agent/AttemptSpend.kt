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
 * Each request reports its usage once before it ends, so several reports in one attempt are several requests: a key
 * pool that moved to its next key after the first one failed (core/llm `KeyPool`). Each is counted, including when the
 * attempt then completes ([abandoned]). A [ChatEvent.UsageSoFar.final] report is a failed request's whole bill
 * (core/llm `reportingBill`, #858): it replaces that request's earlier report, is counted as it is, never raised to what
 * streamed unless it's [ChatEvent.UsageSoFar.partial], and closes the request. What comes after it belongs to the next request: one that completes (its turn
 * reports its own usage, and the final report is counted), or one that streamed and broke without a report (estimated
 * on its own). A report of no tokens at all says the request was billed with no figures (a Responses
 * `response.incomplete` with `usage: null`): it is estimated.
 */
internal class AttemptSpend {
    private class Report(val event: ChatEvent.UsageSoFar, val chars: Int, val pictures: Boolean)

    private val reports = mutableListOf<Report>()

    /** Whether the request after the last final report started answering, and how much it streamed. */
    private var started = false
    private var chars = 0
    private var pictures = false

    fun seen(event: ChatEvent) {
        when (event) {
            is ChatEvent.UsageSoFar -> report(event)
            is ChatEvent.TextDelta -> started(event.text.length)
            is ChatEvent.ReasoningDelta -> started(event.text.length)
            is ChatEvent.ToolCallStarted -> started(event.name.length)
            // Billed, though how much a picture costs isn't known before the usage comes.
            is ChatEvent.Picture -> {
                pictures = true
                started(0)
            }
            is ChatEvent.Completed, ChatEvent.StrictOff -> Unit
        }
    }

    private fun report(event: ChatEvent.UsageSoFar) {
        val open = reports.lastOrNull()?.takeIf { !it.event.final }
        val report = Report(event, chars, pictures)
        if (event.final && open != null) reports[reports.lastIndex] = report else reports += report
        if (event.final) {
            started = false
            chars = 0
            pictures = false
        }
    }

    private fun started(length: Int) {
        started = true
        chars += length
    }

    /**
     * What the failed attempt at [request] was billed, one entry per request; empty when the provider never started
     * answering it. The last request's output is at least what streamed from it, unless its final bill came.
     */
    fun billed(request: ChatRequest): List<Billed> {
        val open = reports.lastOrNull()?.takeIf { !it.event.final }
        val closed = if (open != null) reports.dropLast(1) else reports
        val streamed = UsageEstimate.of(request, chars, pictures)
        val last = when {
            open != null -> listOf(raised(open.event.usage, streamed))
            started -> listOf(Billed(streamed, reported = null))
            else -> emptyList()
        }
        return closed.flatMap { bills(it, request) } + last
    }

    /**
     * Requests of an attempt that were billed but gave way to a later one, which completed and reports its own usage:
     * every report but an open last one (that's the completing request's own), a final one included.
     */
    fun abandoned(request: ChatRequest): List<Billed> {
        val closed = if (reports.lastOrNull()?.event?.final == false) reports.dropLast(1) else reports
        return closed.flatMap { bills(it, request) }
    }

    /** [report]'s request as billed: its usage, or an estimate when it reported no figures; a final one's models too. */
    private fun bills(report: Report, request: ChatRequest): List<Billed> {
        val e = report.event
        val streamed = UsageEstimate.of(request, report.chars, report.pictures)
        val own = when {
            noFigures(e.usage) -> Billed(streamed, reported = null)
            e.partial -> raised(e.usage, streamed)
            else -> Billed(e.usage)
        }.copy(model = e.servedModel)
        return if (e.final) listOf(own) + e.declined.map { Billed(it.usage, it.model) } else listOf(own.copy(model = null))
    }

    /** A report of a request that broke before its end, raised to what streamed: the output beyond the report is estimated. */
    private fun raised(usage: TokenUsage, streamed: TokenUsage): Billed {
        // A picture that came after the report isn't in its counts.
        val own = usage.copy(imageOutput = usage.imageOutput ?: streamed.imageOutput)
        return when {
            noFigures(usage) -> Billed(streamed, reported = null)
            // More streamed than the report counted: its charge, if any, doesn't cover the whole request either.
            streamed.output > usage.output -> Billed(own.copy(output = streamed.output, chargedUsd = null), reported = usage)
            else -> Billed(own)
        }
    }

    private fun noFigures(usage: TokenUsage) = usage.input == 0 && usage.output == 0
}

/**
 * What one request, or one model's attempt in it, was billed; [model] null for the model the request went to.
 * [reported] is the part of [usage] the provider reported, null when Locus estimated all of it: the rest is
 * Locus's estimate ([RunBudget.record]).
 */
data class Billed(val usage: TokenUsage, val model: String? = null, val reported: TokenUsage? = usage) {
    /** [usage] for the usage records, with the part Locus estimated marked ([TokenUsage.estimated]). */
    val logged: TokenUsage get() = usage.copy(estimated = (usage.context - (reported?.context ?: 0)).coerceAtLeast(0))
}
