package dev.locus.core.data.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

/**
 * A JSON-RPC error, sent or received. Codes from the ACP schema's ErrorCode
 * (schema/v1/schema.json, schema-v1.35.0).
 */
class AcpException(val code: Int, message: String, val data: JsonElement? = null) : Exception(message) {
    /**
     * Whether the agent's words are about signing in. ACP's auth_required is -32000, but -32000 is also
     * JSON-RPC's first "server error" code, and agents use it for other errors: Kiro answers a prompt from a
     * suspended account with -32000 "Your User ID is temporarily suspended…", which no sign-in fixes.
     */
    val mentionsSignIn: Boolean get() = SIGN_IN_WORDS.containsMatchIn((message.orEmpty() + " " + data?.toString().orEmpty()))

    companion object {
        private val SIGN_IN_WORDS = Regex(
            """auth[_ -]?required|authenticat|unauthori[sz]ed|\b(log|sign)[ -]?in\b|\blogin\b|\b(logged|signed) out\b|not (logged|signed) in|credential|oauth|api[ _-]?key|\btoken\b""",
            RegexOption.IGNORE_CASE,
        )

        const val PARSE_ERROR = -32700
        const val INVALID_REQUEST = -32600
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val INTERNAL_ERROR = -32603
        const val REQUEST_CANCELLED = -32800
        const val AUTH_REQUIRED = -32000
        const val RESOURCE_NOT_FOUND = -32002
    }
}

/**
 * The agent didn't answer [method] within [timeout]. Not a [kotlinx.coroutines.CancellationException]
 * (as `withTimeout`'s is), so a caller's `runCatching` reports it instead of silently ending the coroutine.
 */
class AcpTimeoutException(val method: String, val timeout: Duration) : Exception("The agent didn't answer $method within $timeout.")

/** The agent's side ended (exited, dropped, stopped) while a request waited for its answer. */
class AcpClosedException(val end: AcpEnd?, val stderrTail: String) : Exception("The agent's connection ended (${end ?: "unknown"}).")

/**
 * JSON-RPC 2.0 over an [AcpTransport], both ways: Locus calls the agent ([request], [notify]) and the
 * agent calls Locus ([Handler]).
 *
 * - Notifications are handed over in the order they arrive (session/update chunks must stay in order).
 *   Requests from the agent run on their own coroutine, so one waiting for the user (a permission card)
 *   doesn't hold up the stream.
 * - A request for a method [Handler.request] doesn't know gets -32601; a [Handler] error is sent as its
 *   own code; anything else as -32603. `$/cancel_request` cancels a running handler, which then answers
 *   -32800.
 * - A line that isn't JSON (a login shell's greeting on stdout) is skipped and counted in [noise]: the
 *   spec forbids it, but failing the session over a banner helps no one. A JSON message that isn't a
 *   valid request gets -32600 when it has an id.
 */
class AcpConnection(
    private val transport: AcpTransport,
    private val scope: CoroutineScope,
    private val handler: Handler,
) {
    interface Handler {
        /** Answers a request from the agent; throw [AcpException] for a JSON-RPC error. */
        suspend fun request(method: String, params: JsonObject): JsonElement

        /** A notification from the agent; unknown ones are ignored. */
        suspend fun notification(method: String, params: JsonObject)
    }

    private val nextId = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    private val running = ConcurrentHashMap<String, Job>()
    private val finished = CompletableDeferred<AcpEnd?>()

    @Volatile var noise = 0
        private set

    @Volatile private var reader: Job? = null

    /** Starts reading the agent's messages. */
    fun start() {
        reader = scope.launch {
            try {
                while (true) {
                    val line = transport.readLine() ?: break
                    if (line.isNotBlank()) dispatch(line)
                }
                // The output ended: give the program a moment to exit, so its code and last stderr are known.
                withTimeoutOrNull(END_WAIT_MS) { while (transport.ended() == null) delay(END_POLL_MS) }
                // And for the rest of its stderr: why it died ("terminate called after throwing…") is often the last thing it wrote.
                withTimeoutOrNull(END_WAIT_MS) { transport.awaitStderr() }
            } finally {
                close(transport.ended())
            }
        }
    }

    /** Completes with how the connection ended. */
    suspend fun awaitEnd(): AcpEnd? = finished.await()

    val isOpen: Boolean get() = !finished.isCompleted

    /**
     * Calls [method] on the agent and returns its result; throws [AcpException], [AcpClosedException], or
     * [AcpTimeoutException] when [timeout] passes first (the request is then abandoned: a late answer is dropped).
     */
    suspend fun request(method: String, params: JsonObject, timeout: Duration? = null): JsonElement {
        if (finished.isCompleted) throw AcpClosedException(transport.ended(), transport.stderrTail())
        val id = nextId.incrementAndGet()
        val answer = CompletableDeferred<JsonElement>()
        pending[id] = answer
        try {
            send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    put("params", params)
                },
            )
            if (timeout == null) return answer.await()
            return withTimeoutOrNull(timeout) { answer.await() } ?: throw AcpTimeoutException(method, timeout)
        } finally {
            pending.remove(id)
        }
    }

    suspend fun notify(method: String, params: JsonObject) {
        if (finished.isCompleted) return
        send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", method)
                put("params", params)
            },
        )
    }

    /** Stops the agent and fails what still waits. */
    suspend fun stop() {
        transport.close()
        close(AcpEnd.Stopped)
        reader?.cancel()
    }

    private fun close(end: AcpEnd?) {
        if (!finished.complete(end)) return
        val error = AcpClosedException(end, transport.stderrTail())
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
        running.values.forEach { it.cancel() }
        running.clear()
    }

    private suspend fun send(message: JsonObject) {
        // runCatching: a pipe and an SSH channel fail with different exceptions, and any of them ends the connection.
        val failure = runCatching { transport.writeLine(JSON.encodeToString(JsonObject.serializer(), message)) }.exceptionOrNull() ?: return
        if (failure is CancellationException) throw failure
        // One end for both, whoever hears of it first: the transport may not know yet that it ended.
        val end = transport.ended() ?: AcpEnd.Disconnected(failure.message)
        close(end)
        throw AcpClosedException(end, transport.stderrTail())
    }

    private suspend fun dispatch(line: String) {
        val message = try {
            JSON.parseToJsonElement(line) as? JsonObject
        } catch (_: Exception) {
            null
        }
        if (message == null) {
            noise++
            return
        }
        val id = message["id"]?.takeUnless { it is JsonNull }
        val method = (message["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        when {
            method == null && id != null -> (id as? JsonPrimitive)?.longOrNull?.let(pending::get)?.let { settle(it, message) }
            method == null -> noise++
            id == null -> notified(method, message["params"] as? JsonObject ?: JsonObject(emptyMap()))
            else -> requested(id, method, message["params"])
        }
    }

    private suspend fun notified(method: String, params: JsonObject) {
        if (method == CANCEL_REQUEST) {
            val target = params["requestId"] ?: return
            running[key(target)]?.cancel(CancellationException(CANCEL_REQUEST))
            return
        }
        try {
            handler.notification(method, params)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A notification has no answer to carry an error; one the handler can't take is dropped.
        }
    }

    private fun requested(id: JsonElement, method: String, rawParams: JsonElement?) {
        val params = rawParams as? JsonObject
        if (rawParams != null && rawParams !is JsonNull && params == null) {
            scope.launch { reply(id, "error" to errorJson(AcpException(AcpException.INVALID_REQUEST, "params must be an object"))) }
            return
        }
        val key = key(id)
        // ATOMIC: the body runs even when a cancel arrives before it's dispatched, so the request is always answered.
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            try {
                // runCatching: whatever a handler throws becomes the request's error answer rather than ending the reader.
                val outcome = runCatching { handler.request(method, params ?: JsonObject(emptyMap())) }
                outcome.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                reply(id, outcome.fold({ "result" to it }, { "error" to errorJson(it) }))
            } catch (e: CancellationException) {
                if (isOpen) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { reply(id, "error" to errorJson(AcpException(AcpException.REQUEST_CANCELLED, "Cancelled"))) }
                throw e
            } finally {
                running.remove(key, currentCoroutineContext()[Job])
            }
        }
        running[key] = job
        if (job.isCompleted) running.remove(key, job)
    }

    /** Answers request [id] with a `result` or an `error` member; a send that fails has nowhere left to go. */
    private suspend fun reply(id: JsonElement, member: Pair<String, JsonElement>) = runCatching {
        send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put(member.first, member.second)
            },
        )
    }

    companion object {
        const val CANCEL_REQUEST = "\$/cancel_request"
        private const val END_WAIT_MS = 1_500L
        private const val END_POLL_MS = 20L

        private fun key(id: JsonElement): String = (id as? JsonPrimitive)?.let { if (it.isString) "s:${it.content}" else "n:${it.content}" } ?: id.toString()

        /** A JSON-RPC error object: an [AcpException] keeps its code; anything else is -32603. */
        private fun errorJson(e: Throwable): JsonObject {
            val acp = e as? AcpException ?: AcpException(AcpException.INTERNAL_ERROR, e.message ?: e::class.simpleName.orEmpty())
            return buildJsonObject {
                put("code", acp.code)
                put("message", acp.message.orEmpty())
                acp.data?.let { put("data", it) }
            }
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
        internal val JSON = Json { ignoreUnknownKeys = true; explicitNulls = false }

        internal fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
        internal fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        internal fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull?.toBooleanStrictOrNull()
        internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
        internal fun JsonElement?.arr(): List<JsonElement> = (this as? kotlinx.serialization.json.JsonArray).orEmpty()
    }
}
