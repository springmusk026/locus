package dev.locus.core.data.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Locus's requests to the agent that wait for an answer ([AcpConnection]), and which of them is the running turn: the
 * [transport] is told ([AcpTransport.turn]) before the prompt is sent and in the same step as its answer is read.
 */
internal class AcpRequests(private val transport: AcpTransport) {
    private val lastId = AtomicLong(0)
    private val waiting = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    @Volatile private var prompt = 0L

    /** A request for [method] is about to be sent: its id, and its answer to come. */
    fun open(method: String): Pair<Long, CompletableDeferred<JsonElement>> {
        val id = lastId.incrementAndGet()
        val answer = CompletableDeferred<JsonElement>()
        waiting[id] = answer
        if (method == PROMPT) {
            prompt = id
            transport.turn(id)
        }
        return id to answer
    }

    /**
     * The answer to come to request [id], a session/prompt the agent got before Android ended Locus ([KeptRun.turn]).
     * Asked for before [AcpConnection.start], so it can't be missed.
     */
    fun expect(id: Long): CompletableDeferred<JsonElement> {
        prompt = id
        // Past every id the ended Locus may have used after the prompt's.
        lastId.set(id + ID_GAP)
        return CompletableDeferred<JsonElement>().also { waiting[id] = it }
    }

    /** Nobody waits for request [id] any more. */
    fun close(id: Long) {
        waiting.remove(id)
        if (id == prompt) transport.turn(null)
    }

    /** The agent answered request [id] with [message]. */
    fun answered(id: JsonElement?, message: JsonObject) {
        val n = (id as? JsonPrimitive)?.longOrNull ?: return
        if (n == prompt) transport.turn(null)
        waiting[n]?.let { settle(it, message) }
    }

    fun fail(error: AcpClosedException) {
        waiting.values.forEach { it.completeExceptionally(error) }
        waiting.clear()
    }

    /** Completes [answer] with a response's result, or fails it with its error. */
    private fun settle(answer: CompletableDeferred<JsonElement>, message: JsonObject) {
        val error = message["error"] as? JsonObject
        if (error != null) {
            val code = (error["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: AcpException.INTERNAL_ERROR
            val text = (error["message"] as? JsonPrimitive)?.contentOrNull ?: "Error $code"
            answer.completeExceptionally(AcpException(code, text, error["data"]))
        } else {
            answer.complete(message["result"] ?: JsonNull)
        }
    }

    companion object {
        /** The request that is a turn: it's answered when the turn ends. */
        const val PROMPT = "session/prompt"
        private const val ID_GAP = 100_000L
    }
}
