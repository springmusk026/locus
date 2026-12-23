package dev.locus.core.llm

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A Chat Completions turn's stored payload ([dev.locus.core.model.Message.rawPayload]: `tool_call_extra_content` and
 * `reasoning_replay`, [OpenAiChatModel.EXTRAS_KEY] and [ChatReasoning.KEY]) as a copy without keys keeps it (a backup
 * without keys, #847). It doesn't repeat the turn's text or calls, and its reasoning text goes back as plain text, so it
 * is cleaned in place rather than dropped: DeepSeek refuses a request with tools when an earlier assistant turn lacks its
 * `reasoning_content` (api-docs.deepseek.com/guides/thinking_mode).
 *
 * - `reasoning_replay.text` is cleaned with [text]; `source` and `field` stay.
 * - `reasoning_replay.details` (OpenRouter) go when [holds] says they hold a key, or when they bind to the prefix
 *   ([bindsToPrefix]) and something the model sees changed in or before this turn ([changedBefore]).
 * - each call's `extra_content` stays unless it holds a key, when that call's entry goes.
 *
 * Returns null when the payload isn't this shape (it doesn't parse, or has members this doesn't know): the caller decides.
 */
object ChatPayloadCopy {
    /** The payload to keep: [raw] itself when nothing changed, null when nothing is left. */
    class Kept(val raw: String?)

    private val KNOWN = setOf(OpenAiChatModel.EXTRAS_KEY, ChatReasoning.KEY)
    private val REASONING_KNOWN = setOf("source", "field", "text", "details")

    fun of(raw: String, changedBefore: Boolean, holds: (JsonElement) -> Boolean, text: (String) -> String): Kept? {
        val obj = runCatching { LlmJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        if (obj == null || !KNOWN.containsAll(obj.keys)) return null
        val out = buildMap {
            (obj[OpenAiChatModel.EXTRAS_KEY] as? JsonObject)?.let { extras ->
                JsonObject(extras.filter { (id, extra) -> !holds(JsonObject(mapOf(id to extra))) }).takeIf { it.isNotEmpty() }?.let { put(OpenAiChatModel.EXTRAS_KEY, it) }
            }
            (obj[ChatReasoning.KEY] as? JsonObject)?.let { reasoning(it, raw, changedBefore, holds, text) }?.let { put(ChatReasoning.KEY, it) }
        }
        val kept = JsonObject(out)
        return Kept(
            when {
                kept == obj -> raw
                kept.isEmpty() -> null
                else -> kept.toString()
            },
        )
    }

    /** The reasoning to keep, or null when nothing of it is left to send back. */
    private fun reasoning(r: JsonObject, raw: String, changedBefore: Boolean, holds: (JsonElement) -> Boolean, text: (String) -> String): JsonObject? {
        val dropDetails = r["details"]?.let { holds(it) || (changedBefore && bindsToPrefix(raw)) } == true
        val kept = r.mapNotNull { (k, v) ->
            when {
                k == "details" && dropDetails -> null
                k == "text" && v is JsonPrimitive && v.isString -> k to JsonPrimitive(text(v.content))
                k !in REASONING_KNOWN && holds(v) -> null
                else -> k to v
            }
        }.toMap()
        return JsonObject(kept).takeIf { "details" in it || "text" in it }
    }
}
