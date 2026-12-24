package dev.locus.core.data.wire

import dev.locus.core.model.ApiFormat
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.Json

/** Anthropic's Messages API. Events and errors after a 200: https://platform.claude.com/docs/en/build-with-claude/streaming. */
internal class AnthropicWire : WireFormat(config("Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5")) {
    override fun key(request: WireRequest) = request.header("x-api-key")

    private fun block(index: Int, start: JsonObjectBuilder.() -> Unit, deltas: List<JsonObject>) =
        event("content_block_start") { put("index", index); put("content_block", buildJsonObject(start)) } +
            deltas.joinToString("") { event("content_block_delta") { put("index", index); put("delta", it) } } +
            event("content_block_stop") { put("index", index) }

    private fun delta(type: String, field: String, value: String) = buildJsonObject { put("type", type); put(field, value) }

    override fun stream(reply: Reply): WireStream {
        val blocks = buildList<(Int) -> String> {
            reply.thought?.let { thought ->
                add { i -> block(i, { put("type", "thinking"); put("thinking", ""); put("signature", "") }, words(thought).map { delta("thinking_delta", "thinking", it) } + delta("signature_delta", "signature", SIGNATURE)) }
            }
            add { i -> block(i, { put("type", "text"); put("text", "") }, words(reply.text).map { delta("text_delta", "text", it) }) }
            reply.call?.let { call ->
                add { i ->
                    block(i, { put("type", "tool_use"); put("id", call.id); put("name", call.tool); putJsonObject("input") {} }, halves(call.arguments).map { delta("input_json_delta", "partial_json", it) })
                }
            }
        }
        val start = event("message_start") {
            putJsonObject("message") { put("id", "msg_1"); put("role", "assistant"); putJsonArray("content") {}; putJsonObject("usage") { put("input_tokens", 10); put("output_tokens", 1) } }
        }
        return WireStream(
            start + event("ping") {} + blocks.mapIndexed { i, block -> block(i) }.joinToString(""),
            event("message_delta") { putJsonObject("delta") { put("stop_reason", if (reply.call == null) "end_turn" else "tool_use") }; putJsonObject("usage") { put("output_tokens", 20) } } +
                event("message_stop") {},
        )
    }

    override fun streamError(message: String) = event("error") { putJsonObject("error") { put("type", "overloaded_error"); put("message", message) } }

    /** https://platform.claude.com/docs/en/api/errors */
    override fun errorBody(status: Int, message: String, waitSeconds: Int?) = buildJsonObject {
        put("type", "error")
        putJsonObject("error") { put("type", TYPES[status] ?: "api_error"); put("message", message) }
    }

    override fun problems(request: WireRequest): List<String> = buildList {
        // API overview, request headers: `anthropic-version` is required, and so is a credential.
        // https://platform.claude.com/docs/en/api/overview
        if (key(request).isNullOrBlank() || request.header("anthropic-version") == null) add("The x-api-key and anthropic-version headers are required")
        // API reference: `max_tokens`, `messages` and `model` aren't optional.
        // https://platform.claude.com/docs/en/api/messages/create
        listOf("model", "max_tokens", "messages").filter { it !in request.json }.forEach { add("$it: Field required") }
        val turns = turns(request.json.objects("messages"))
        turns.forEachIndexed { i, (_, blocks) ->
            // API reference, text block: `minLength: 1`.
            if (blocks.any { it.text("type") == "text" && it.text("text").isNullOrEmpty() }) add("messages.$i: text content blocks must be non-empty")
            // Handle tool calls: "Tool result blocks must immediately follow their corresponding tool use blocks", and "the
            // tool_result blocks must come FIRST in the content array".
            // https://platform.claude.com/docs/en/agents-and-tools/tool-use/handle-tool-calls
            val calls = blocks.filter { it.text("type") == "tool_use" }.map { it.text("id") }
            val results = turns.getOrNull(i + 1)?.second.orEmpty().takeWhile { it.text("type") == "tool_result" }.map { it.text("tool_use_id") }
            addAll(unmatched(calls, results))
            if (calls.isNotEmpty() && !thoughtIsWhole(blocks)) add("messages.$i: the thinking block isn't the one the model wrote")
        }
        // API reference, tool use `id`: `pattern: ^[a-zA-Z0-9_-]+$`.
        turns.flatMap { it.second }.mapNotNull { it.text("id") }.filterNot { ID.matches(it) }.forEach { add("$it: not a tool use id") }
        val orphans = turns.firstOrNull()?.second.orEmpty().any { it.text("type") == "tool_result" }
        if (orphans) add("messages.0: a tool_result with no tool_use before it")
    }

    /** "Consecutive `user` or `assistant` turns in your request will be combined into a single turn" (API reference). */
    private fun turns(messages: List<JsonObject>): List<Pair<String?, List<JsonObject>>> = buildList {
        for (message in messages) {
            val role = message.text("role")
            val blocks = message.text("content")?.let { listOf(buildJsonObject { put("type", "text"); put("text", it) }) } ?: message.objects("content")
            if (lastOrNull()?.first == role) add(role to removeAt(lastIndex).second + blocks) else add(role to blocks)
        }
    }

    /**
     * Thinking with tool use: "send the assistant message whole, with every `thinking` and `redacted_thinking` block in its
     * original order". https://platform.claude.com/docs/en/build-with-claude/thinking/reference/tool-use
     */
    private fun thoughtIsWhole(blocks: List<JsonObject>): Boolean =
        blocks.firstOrNull()?.let { it.text("type") == "thinking" && it.text("thinking") == THOUGHT && it.text("signature") == SIGNATURE } == true

    private companion object {
        val TYPES = mapOf(400 to "invalid_request_error", 429 to "rate_limit_error", 529 to "overloaded_error")
        val ID = Regex("^[a-zA-Z0-9_-]+$")
    }
}

/**
 * The Gemini API's own format, `streamGenerateContent?alt=sse`:
 * https://aistudio.google.com/api-reference/generate-content/stream-generate-content. A call comes whole in one event.
 */
internal class GeminiWireFormat : WireFormat(config("Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-4-neon")) {
    /** https://aistudio.google.com/docs/api-key.md: `-H "x-goog-api-key: YOUR_API_KEY"`. */
    override fun key(request: WireRequest) = request.header("x-goog-api-key")

    private fun chunk(finish: String? = null, part: JsonObject?) = event {
        putJsonArray("candidates") {
            add(buildJsonObject {
                putJsonObject("content") { put("role", "model"); put("parts", JsonArray(listOfNotNull(part))) }
                finish?.let { put("finishReason", it) }
            })
        }
    }

    override fun stream(reply: Reply): WireStream {
        val thinking = reply.thought?.let { thought -> words(thought).map { chunk(part = buildJsonObject { put("text", it); put("thought", true) }) } }.orEmpty()
        val text = words(reply.text).map { chunk(part = buildJsonObject { put("text", it) }) }
        val call = reply.call?.let { call ->
            chunk(part = buildJsonObject {
                putJsonObject("functionCall") { put("id", call.id); put("name", call.tool); put("args", Json.parseToJsonElement(call.arguments)) }
                put("thoughtSignature", SIGNATURE)
            })
        }
        return WireStream((thinking + text + listOfNotNull(call)).joinToString(""), chunk("STOP", null))
    }

    override fun streamError(message: String) = "data: ${errorBody(UNAVAILABLE, message, null)}\n\n"

    /** A rate limit's wait is in the body here (`google.rpc.RetryInfo`), not in a header. */
    override fun error(status: Int, message: String, waitSeconds: Int?): Answer {
        val plain = super.error(status, message, waitSeconds)
        return Answer(plain.steps, status, plain.headers - "Retry-After")
    }

    override fun errorBody(status: Int, message: String, waitSeconds: Int?) = buildJsonObject {
        putJsonObject("error") {
            put("code", status)
            put("message", message)
            put("status", STATUSES[status] ?: "INTERNAL")
            waitSeconds?.let { s ->
                putJsonArray("details") { add(buildJsonObject { put("@type", "type.googleapis.com/google.rpc.RetryInfo"); put("retryDelay", "${s}s") }) }
            }
        }
    }

    override fun problems(request: WireRequest): List<String> = buildList {
        val contents = request.json.objects("contents")
        if (key(request).isNullOrBlank()) add("No API key")
        contents.forEachIndexed { i, content ->
            val parts = content.objects("parts")
            // API reference, `Content.role`: "Must be either 'user' or 'model'."
            // https://aistudio.google.com/api-reference/generate-content
            if (content.text("role") !in setOf("user", "model")) add("contents[$i]: role must be user or model")
            // Function calling guide: "Always include the exact `id` from the `function_call`", in the user turn after the call's.
            // https://aistudio.google.com/docs/function-calling.md?generate-content=true
            val calls = parts.mapNotNull { it.child("functionCall") }
            val results = contents.getOrNull(i + 1)?.objects("parts").orEmpty().mapNotNull { it.child("functionResponse") }
            addAll(unmatched(calls.map { it.text("id") }, results.map { it.text("id") }))
            // Thought signatures guide: "The first functionCall part in each step of the current turn must include its
            // thought_signature", passed back "exactly as received"; without it, a 400.
            // https://aistudio.google.com/docs/thought-signatures.md?generate-content=true
            if (calls.isNotEmpty() && parts.first { "functionCall" in it }["thoughtSignature"] != JsonPrimitive(SIGNATURE)) {
                add("Function call ${calls.first().text("name")} in the ${i + 1}. content block is missing a thought_signature")
            }
        }
    }

    private companion object {
        const val UNAVAILABLE = 503
        val STATUSES = mapOf(400 to "INVALID_ARGUMENT", 429 to "RESOURCE_EXHAUSTED", 503 to "UNAVAILABLE")
    }
}
