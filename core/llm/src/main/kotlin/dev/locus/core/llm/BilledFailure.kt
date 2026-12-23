package dev.locus.core.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.isActive

/**
 * Reads one request's reply with [block] and, when it fails after the provider reported what it billed, emits that bill
 * once as a final [ChatEvent.UsageSoFar] before the same exception goes on (#858). Providers bill a request that fails
 * after they answered it (a Gemini `MALFORMED_FUNCTION_CALL`, a Responses `response.incomplete` without text, an error
 * event or a dropped connection after the usage came), and without this report core/agent `AttemptSpend` could only
 * estimate it, or miss it when a key pool's next key then answered.
 *
 * [bill] is the adapter's last known bill for the request, or null when it knows none: then nothing is reported and
 * the agent loop estimates the attempt as before. A request that completed reports nothing here (its turn carries its
 * usage), and neither does one that was cancelled, or one whose failure came from the collector downstream (Flow
 * exception transparency: nothing may be emitted after the collector threw). Every other failure counts, an
 * [java.io.IOException] (a dropped connection, [StreamIdleException]) and a size limit's [LlmException] too.
 */
internal suspend fun FlowCollector<ChatEvent>.reportingBill(
    bill: () -> ChatEvent.UsageSoFar?,
    block: suspend FlowCollector<ChatEvent>.() -> Unit,
) {
    val downstream = this
    var collectorFailed = false
    var ended = false
    val guarded = FlowCollector<ChatEvent> { event ->
        try {
            downstream.emit(event)
        } catch (e: Throwable) {
            collectorFailed = true
            throw e
        }
        if (event is ChatEvent.Completed || (event is ChatEvent.UsageSoFar && event.final)) ended = true
    }
    try {
        guarded.block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!collectorFailed && !ended && currentCoroutineContext().isActive) {
            runCatching(bill).getOrNull()?.let { downstream.emit(it.copy(final = true)) }
        }
        throw e
    }
}
