package dev.locus.core.data.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A provider's own encoding of an assistant turn (`messages.rawPayload`), as a backup without keys keeps it (#847). It is
 * replayed to the provider verbatim, signatures and all, so its text is never edited: a payload that holds anything the
 * cleaning would take out goes as null, and every adapter then builds the turn from its parts, as it does for a turn
 * from another provider (docs/design/backup.md, "What a cleaned chat sends"). Signatures and encrypted reasoning are
 * opaque and not read; key names count only inside a call's arguments.
 *
 * On newer Claude models a thinking block's signature covers everything before it, so in a chat where something the
 * model sees changed, the later Anthropic turns lose their `thinking` and `redacted_thinking` blocks ([withoutThinking]),
 * as the app's own recovery leaves them out (core/llm `AnthropicHistory.forWire`).
 */
internal object RawPayloads {
    const val ANTHROPIC = "ANTHROPIC_MESSAGES"
    private val THINKING = setOf("thinking", "redacted_thinking")
    private val CALLS = setOf("tool_use", "server_tool_use")
    private val OPAQUE = setOf("signature", "thoughtSignature", "thought_signature", "encrypted_content")

    /** Whether [raw] holds anything [t] would take out of it. */
    fun holds(raw: String, t: BackupText): Boolean {
        val parsed = if (t.mayHold(raw)) runCatching { Json.parseToJsonElement(raw) }.getOrNull() else null
        return when {
            !t.mayHold(raw) -> false
            parsed == null -> t.scrub(raw) != raw
            else -> holds(parsed, t)
        }
    }

    private fun holds(e: JsonElement, t: BackupText): Boolean = when (e) {
        is JsonObject -> holdsIn(e, t)
        is JsonArray -> e.any { holds(it, t) }
        // A number too: a vault value of digits (true, false and null never change).
        is JsonPrimitive -> t.scrub(e.content) != e.content && (e.isString || e.content !in setOf("true", "false", "null"))
    }

    private fun holdsIn(o: JsonObject, t: BackupText): Boolean {
        val type = (o["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return o.entries.any { (k, v) ->
            when {
                // A key can hold a key too (`{"sk-…": 1}`).
                t.scrub(k) != k -> true
                k in OPAQUE || (type == "redacted_thinking" && k == "data") -> false
                // A call's arguments: Anthropic's `input`, Gemini's `functionCall.args`, Responses' `arguments` (JSON in a string).
                (k == "input" && type in CALLS) || (k == "args" && v is JsonObject) -> v.toString().let { t.arguments(it) != it }
                k == "arguments" && v is JsonPrimitive && v.isString -> t.arguments(v.content) != v.content
                else -> holds(v, t)
            }
        }
    }

    /** An Anthropic turn's [raw] without its thinking blocks; null when nothing else is left; as it was without any. */
    fun withoutThinking(raw: String): String? {
        val blocks = if ("thinking" in raw) runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() else null
        val kept = blocks?.filterNot { ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.content in THINKING }
        return when {
            blocks == null || kept == null || kept.size == blocks.size -> raw
            kept.isEmpty() -> null
            else -> JsonArray(kept).toString()
        }
    }
}
