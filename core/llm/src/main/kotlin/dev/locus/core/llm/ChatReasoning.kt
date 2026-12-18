package dev.locus.core.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Reasoning a Chat Completions server streamed, kept on the turn and sent back with it (#527), for the hosts whose
 * docs ask for it. Interleaved-thinking models reason between tool calls and expect that reasoning back on the
 * assistant message that made the calls; a request without it is refused or loses the model's chain of thought
 * mid-task. Checked 2026-12-17:
 *
 * - DeepSeek (api-docs.deepseek.com/guides/thinking_mode): with `tools` in the request, "the `reasoning_content` must be
 *   fully passed back to the API in all subsequent requests", "even for turns where the model did not perform a tool
 *   call"; "If your code does not correctly pass back `reasoning_content`, the API will return a 400 error." Without
 *   tools it is ignored.
 * - Kimi / Moonshot (platform.kimi.ai/docs/guide/use-thinking-models): in multi-step tool calls, "pass the complete
 *   assistant message back as-is, including `reasoning_content`".
 * - OpenRouter (openrouter.ai/docs/use-cases/reasoning-tokens): `reasoning_details` streams in
 *   `choices[].delta.reasoning_details` ("The complete reasoning sequence is built by concatenating all chunks in
 *   order") and goes back as `reasoning_details` on the assistant message, "useful specifically for tool calling";
 *   the plain `reasoning` string (alias `reasoning_content`) is the simpler form for models that return only text.
 * - Alibaba DashScope: refuses a thinking-mode tool-call turn without it ("thinking is enabled but reasoning_content is
 *   missing in assistant tool call message", reported for Kimi there).
 *
 * Only those hosts: elsewhere the field isn't documented, and Groq refuses unknown message properties. Reasoning goes
 * back only to the host and model that wrote it ([source]): another model can't read it, and a backup model or a
 * switch rebuilds the turn without it. A server that refuses it anyway gets the request without it, remembered
 * ([RejectedFields.Field.REASONING_REPLAY]).
 */
internal object ChatReasoning {
    /** In [dev.locus.core.model.Message.rawPayload] for this format: the reasoning to send back, and who wrote it. */
    const val KEY = "reasoning_replay"

    private val HOSTS = setOf("api.deepseek.com", "api.moonshot.ai", "api.moonshot.cn", "openrouter.ai", "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com")

    /** Whether the host at [baseUrl] documents reasoning sent back. */
    fun replays(baseUrl: String): Boolean = host(baseUrl) in HOSTS

    /** Who wrote a turn's reasoning: host and model. */
    fun source(baseUrl: String, model: String): String = "${host(baseUrl)}|${model.trim()}"

    private fun host(baseUrl: String): String =
        runCatching { java.net.URI(baseUrl.trim()).host?.lowercase()?.removePrefix("www.") }.getOrNull().orEmpty()

    /** One reply's reasoning as it streams: the text and the field it came in, and OpenRouter's `reasoning_details`. */
    class Collector {
        private val text = StringBuilder()
        private var field: String? = null
        private val details = mutableListOf<JsonObject>()

        /** Reads a chunk's `delta`. Returns the text to show, if any. */
        fun add(delta: JsonObject): String? {
            (delta["reasoning_details"] as? JsonArray)?.forEach { (it as? JsonObject)?.let(::addDetail) }
            val name = TEXT_FIELDS.firstOrNull { !delta.string(it).isNullOrEmpty() } ?: return null
            val piece = delta.string(name)!!
            if (field == null) field = name
            text.appendCapped(piece, StreamLimits.Default.textChars, "a reply's reasoning")
            return piece
        }

        /** A detail chunk joins the one before it when it continues the same block (same `index` and `type`). */
        private fun addDetail(item: JsonObject) {
            val last = details.lastOrNull()
            if (last == null || !continues(last, item)) {
                details += item
                return
            }
            details[details.lastIndex] = JsonObject(last + item.mapValues { (k, v) -> joined(k, last.string(k), v) })
        }

        private fun continues(last: JsonObject, item: JsonObject): Boolean =
            item["index"] != null && last["index"] == item["index"] && last.string("type") == item.string("type")

        /** A text field's chunk after the text before it; any other field as the later chunk has it. */
        private fun joined(key: String, before: String?, value: JsonElement): JsonElement {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            return if (key in JOINED && before != null && text != null) JsonPrimitive(before + text) else value
        }

        /** What the turn keeps, or null when there is nothing to send back. */
        fun payload(source: String): JsonObject? {
            if (details.isEmpty() && text.isEmpty()) return null
            return buildJsonObject {
                put("source", source)
                if (details.isNotEmpty()) put("details", JsonArray(details)) else {
                    put("field", field ?: TEXT_FIELDS.first())
                    put("text", text.toString())
                }
            }
        }
    }

    /** Whether a built request body carries reasoning sent back. */
    fun sent(body: JsonObject): Boolean = (body["messages"] as? JsonArray)?.any { m ->
        (m as? JsonObject)?.let { o -> o.containsKey("reasoning_details") || TEXT_FIELDS.any(o::containsKey) } == true
    } == true

    /** The field and value to put on the assistant message rebuilt from [raw], when [source] wrote it. */
    fun replay(raw: String?, source: String): Pair<String, JsonElement>? {
        val kept = raw?.let { runCatching { LlmJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            ?.get(KEY) as? JsonObject
        if (kept == null || kept.string("source") != source) return null
        val details = (kept["details"] as? JsonArray)?.takeIf { it.isNotEmpty() }
        val text = (kept["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
        val field = kept.string("field")?.takeIf { it in TEXT_FIELDS } ?: TEXT_FIELDS.first()
        return when {
            details != null -> "reasoning_details" to details
            text != null -> field to JsonPrimitive(text)
            else -> null
        }
    }

    /**
     * Whether error words refuse the reasoning sent back, for the one retry without it: they name the field and don't
     * ask for more of it (DeepSeek's "reasoning_content … must be passed back" wants it on a turn that has none, which
     * sending less can't fix).
     */
    fun refuses(errorText: String): Boolean = FieldRefusal.names(errorText, REPLAY_FIELDS) && WANTS_MORE.none { it in errorText.lowercase() }

    /** Whether error words name a field reasoning is sent back in. */
    fun named(errorText: String): Boolean = errorText.lowercase().let { text -> REPLAY_FIELDS.any { it in text } }

    /** Where servers put reasoning text in a delta, in the order they're read. */
    private val TEXT_FIELDS = listOf("reasoning_content", "reasoning")
    private val REPLAY_FIELDS = listOf("reasoning_content", "reasoning_details")
    private val JOINED = setOf("text", "summary", "data")
    private val WANTS_MORE = listOf("missing", "must be passed", "required")
}

/**
 * Whether a Chat Completions turn's stored payload ([dev.locus.core.model.Message.rawPayload]) carries reasoning that
 * is checked against what came before it: OpenRouter's `reasoning_details` with a `signature` (Claude) or encrypted
 * data (`reasoning.encrypted`). Such a turn can't be kept word for word after a summary that changes the transcript
 * before it (core/agent `Compaction.keepsTurnsAfterSummary`).
 */
fun bindsToPrefix(raw: String?): Boolean {
    val kept = raw?.takeIf { ChatReasoning.KEY in it }
        ?.let { runCatching { LlmJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        ?.get(ChatReasoning.KEY) as? JsonObject
    val details = kept?.get("details") as? JsonArray ?: return false
    return details.any { d -> (d as? JsonObject)?.let { !it.string("signature").isNullOrEmpty() || it.string("type") == "reasoning.encrypted" } == true }
}
