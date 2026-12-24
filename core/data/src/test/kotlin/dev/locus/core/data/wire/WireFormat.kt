package dev.locus.core.data.wire

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** A model's reply, before a format puts it on the wire. A [thought] comes with whatever the format signs it with. */
internal class Reply(val text: String, val thought: String? = null, val call: WireCall? = null)

internal class WireCall(val id: String, val tool: String, val arguments: String)

/** [reply][Reply] as a stream: [body] is everything it says, [end] the events that say it is complete. */
internal class WireStream(val body: String, val end: String)

/**
 * One provider format: how its server streams a reply, reports an error, and reads a request. [problems] holds only
 * rules the provider writes down; each has the page it is from, all read on 2026-12-24.
 */
internal abstract class WireFormat(val config: ProviderConfig) {
    abstract fun stream(reply: Reply): WireStream

    /** The event that says the reply failed, after the 200 went out. */
    abstract fun streamError(message: String): String

    /** The body of an HTTP error. */
    protected abstract fun errorBody(status: Int, message: String, waitSeconds: Int?): JsonObject

    /** What the provider would refuse in [request]; empty when it would answer. */
    abstract fun problems(request: WireRequest): List<String>

    /** The API key [request] carries. */
    abstract fun key(request: WireRequest): String?

    /** An HTTP error with [message]; with [waitSeconds], also the wait the format asks for. */
    open fun error(status: Int, message: String, waitSeconds: Int?): Answer = Answer(
        listOf(Step.Send(errorBody(status, message, waitSeconds).toString()), Step.End),
        status,
        mapOf("Content-Type" to "application/json") + listOfNotNull(waitSeconds?.let { "Retry-After" to "$it" }),
    )

    companion object {
        /** What the model's thinking is signed with, in whichever field the format has for it. */
        const val SIGNATURE = "c2lnbmVkLWJ5LXRoZS1zZXJ2ZXI="

        fun all(): List<WireFormat> = listOf(ChatCompletionsWire(), ResponsesWire(), AnthropicWire(), GeminiWireFormat())

        fun config(name: String, format: ApiFormat, baseUrl: String, model: String) =
            ProviderConfig("wire", name, format, baseUrl, model, contextWindow = 100_000)
    }
}

/** [text] in pieces of a word each, as models stream. */
internal fun words(text: String): List<String> = text.split(Regex("(?<= )"))

/** [text] in two halves. */
internal fun halves(text: String): List<String> = listOf(text.take(text.length / 2), text.drop(text.length / 2))

internal fun event(name: String? = null, data: JsonObjectBuilder.() -> Unit): String {
    val json = buildJsonObject {
        name?.let { put("type", it) }
        data()
    }
    return (name?.let { "event: $it\n" } ?: "") + "data: $json\n\n"
}

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.objects(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
internal fun JsonObject.child(key: String): JsonObject? = this[key] as? JsonObject

/** Calls that [answered] lacks, and answers no call in [called] asked for. */
internal fun unmatched(called: List<String?>, answered: List<String?>): List<String> =
    called.filter { it !in answered }.map { "No result for call $it" } + answered.filter { it !in called }.map { "A result for $it, which no call asked for" }

/**
 * Chat Completions, as OpenRouter serves it (it also streams reasoning, which OpenAI's own endpoint doesn't).
 * Streams: https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create and
 * https://openrouter.ai/docs/guides/best-practices/reasoning-tokens. Errors, also after a 200:
 * https://openrouter.ai/docs/api/reference/errors-and-debugging.
 */
internal class ChatCompletionsWire : WireFormat(config("OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "deepseek/deepseek-v4-pro")) {
    override fun key(request: WireRequest) = request.header("Authorization")?.removePrefix("Bearer ")

    private fun chunk(finish: String? = null, delta: JsonObjectBuilder.() -> Unit) = event {
        put("choices", JsonArray(listOf(buildJsonObject {
            put("index", 0)
            put("delta", buildJsonObject(delta))
            put("finish_reason", finish)
        })))
    }

    private fun detail(text: String?, signature: String?) = buildJsonObject {
        put("type", "reasoning.text")
        put("index", 0)
        text?.let { put("text", it) }
        signature?.let { put("signature", it) }
    }

    override fun stream(reply: Reply): WireStream {
        val thinking = reply.thought?.let { thought ->
            words(thought).map { chunk { put("reasoning", it); put("reasoning_details", JsonArray(listOf(detail(it, null)))) } } +
                chunk { put("reasoning_details", JsonArray(listOf(detail(null, SIGNATURE)))) }
        }.orEmpty()
        val call = reply.call?.let { call ->
            halves(call.arguments).mapIndexed { i, half ->
                chunk {
                    put("tool_calls", JsonArray(listOf(buildJsonObject {
                        put("index", 0)
                        if (i == 0) put("id", call.id)
                        putJsonObject("function") {
                            if (i == 0) put("name", call.tool)
                            put("arguments", half)
                        }
                    })))
                }
            }
        }.orEmpty()
        val text = words(reply.text).map { chunk { put("content", it) } }
        return WireStream(
            (thinking + text + call).joinToString(""),
            chunk(if (reply.call == null) "stop" else "tool_calls") {} + "data: [DONE]\n\n",
        )
    }

    override fun streamError(message: String) = event {
        putJsonObject("error") { put("code", 502); put("message", message) }
        put("choices", JsonArray(listOf(buildJsonObject { put("index", 0); putJsonObject("delta") { put("content", "") }; put("finish_reason", "error") })))
    }

    override fun errorBody(status: Int, message: String, waitSeconds: Int?) = buildJsonObject { putJsonObject("error") { put("code", status); put("message", message) } }

    override fun problems(request: WireRequest): List<String> = buildList {
        val messages = request.json.objects("messages")
        if (key(request).isNullOrBlank()) add("No API key")
        // API reference: `model`, and `messages` with at least one item, are the body's required fields.
        if (request.json.text("model") == null || messages.isEmpty()) add("model and messages are required")
        messages.forEachIndexed { i, message ->
            val calls = message.objects("tool_calls")
            // API reference, assistant message `content`: "Required unless `tool_calls` or `function_call` is specified."
            if ((message["content"] ?: JsonNull) == JsonNull && calls.isEmpty()) add("messages[$i]: content is required")
            // API reference, `tool_call_id`: "Tool call that this message is responding to."
            // Function calling guide: "If you continue the conversation, return a result for each call."
            // https://developers.openai.com/api/docs/guides/function-calling
            val results = messages.drop(i + 1).takeWhile { it.text("role") == "tool" }.map { it.text("tool_call_id") }
            if (message.text("role") != "tool") addAll(unmatched(calls.map { it.text("id") }, results))
            // Reasoning guide: "the entire sequence of consecutive reasoning blocks must match the outputs generated by the
            // model during the original request". https://openrouter.ai/docs/guides/best-practices/reasoning-tokens
            if (calls.isNotEmpty() && message.objects("reasoning_details").singleOrNull()?.let { it.text("text") == THOUGHT && it.text("signature") == SIGNATURE } != true) {
                add("messages[$i]: the reasoning_details aren't the ones the model wrote")
            }
        }
    }
}

/**
 * OpenAI's Responses API. Events: https://developers.openai.com/api/docs/guides/streaming-responses and
 * https://developers.openai.com/api/docs/guides/function-calling.
 */
internal class ResponsesWire : WireFormat(config("OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6")) {
    override fun key(request: WireRequest) = request.header("Authorization")?.removePrefix("Bearer ")

    private var items = 0

    private fun item(type: String, fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", type)
        put("id", "${type.take(2)}_${items++}")
        fields()
    }

    /** An item from its first event, where it is still empty, to its last, with [deltas] between. */
    private fun streamed(item: JsonObject, deltas: List<String>) =
        event("response.output_item.added") { put("item", JsonObject(item + item.keys.intersect(EMPTY.keys).associateWith { EMPTY.getValue(it) })) } + deltas.joinToString("") + event("response.output_item.done") { put("item", item) }

    override fun stream(reply: Reply): WireStream {
        val thinking = reply.thought?.let {
            item("reasoning") {
                put("summary", JsonArray(listOf(buildJsonObject { put("type", "summary_text"); put("text", it) })))
                put("encrypted_content", SIGNATURE)
            }
        }
        val message = item("message") {
            put("role", "assistant")
            put("content", JsonArray(listOf(buildJsonObject { put("type", "output_text"); put("text", reply.text) })))
        }
        val call = reply.call?.let {
            item("function_call") { put("call_id", it.id); put("name", it.tool); put("arguments", it.arguments) }
        }
        fun deltas(type: String, pieces: List<String>) = pieces.map { piece -> event(type) { put("delta", piece) } }
        val body = event("response.created") { putJsonObject("response") { put("id", "resp_1"); put("status", "in_progress") } } +
            thinking?.let { streamed(it, deltas("response.reasoning_summary_text.delta", words(reply.thought))) }.orEmpty() +
            streamed(message, deltas("response.output_text.delta", words(reply.text))) +
            call?.let { streamed(it, deltas("response.function_call_arguments.delta", halves(reply.call.arguments))) }.orEmpty()
        return WireStream(body, event("response.completed") {
            putJsonObject("response") {
                put("id", "resp_1")
                put("status", "completed")
                put("output", JsonArray(listOfNotNull(thinking, message, call)))
            }
        })
    }

    override fun streamError(message: String) = event("response.failed") {
        putJsonObject("response") {
            put("id", "resp_1")
            put("status", "failed")
            putJsonObject("error") { put("code", "server_error"); put("message", message) }
        }
    }

    override fun errorBody(status: Int, message: String, waitSeconds: Int?) = buildJsonObject {
        putJsonObject("error") { put("message", message); put("type", if (status == RATE_LIMITED) "rate_limit_error" else "server_error"); put("code", JsonNull) }
    }

    override fun problems(request: WireRequest): List<String> = buildList {
        val input = request.json.objects("input")
        if (key(request).isNullOrBlank()) add("No API key")
        // API reference, message item: `content` and `role` are required.
        // https://developers.openai.com/api/reference/resources/responses/methods/create
        input.filter { it.text("type") == "message" }.forEach {
            if (it.text("role") == null || (it["content"] ?: JsonNull) == JsonNull || it["content"] == JsonArray(emptyList())) add("A message needs role and content")
        }
        // Function calling guide: a result refers to a call by its `call_id`, and "return a result for each call".
        // https://developers.openai.com/api/docs/guides/function-calling
        addAll(unmatched(input.filter { it.text("type") == "function_call" }.map { it.text("call_id") }, input.filter { it.text("type") == "function_call_output" }.map { it.text("call_id") }))
        // Same guide: "any reasoning items returned in model responses with tool calls must also be passed back with tool call
        // outputs"; with `store: false` that is the item with its `encrypted_content`.
        // https://developers.openai.com/api/docs/guides/reasoning
        val thoughts = input.count { it.text("type") == "reasoning" && it.text("encrypted_content") == SIGNATURE }
        if (thoughts != input.count { it.text("type") == "function_call" }) add("The call's reasoning item is missing")
    }

    private companion object {
        const val RATE_LIMITED = 429
        val EMPTY = mapOf("arguments" to JsonPrimitive(""), "content" to JsonArray(emptyList()), "summary" to JsonArray(emptyList()))
    }
}

/** The model's thinking before the one tool call of the tests' chat; the rules look for it coming back unchanged. */
internal const val THOUGHT = "The note needs a name. "

