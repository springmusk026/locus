package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * Replies around something the user left out of the context (core/agent `LeftOut`, docs/design/leave-out.md). Pure
 * functions over a stored turn: the store is never changed, only what one request carries.
 */

private const val TEXT = "text"
private val SAID = setOf(TEXT, "connector_text", "thinking", "redacted_thinking")

/**
 * The reply [m] without the reasoning it sends back when that is checked against the messages before it, for a reply
 * written before one of them was left out: Responses and ChatGPT encrypt it, Gemini signs it, and OpenRouter's
 * `reasoning_details` may be either ([bindsToPrefix]). Its text and calls are then sent as any other provider's reply is.
 * Anthropic's stays: the adapter asks the API to drop the blocks that don't match ([ThinkingBinding]).
 */
fun withoutBoundReasoning(m: Message): Message = when (m.format) {
    ApiFormat.OPENAI_RESPONSES, ApiFormat.CHATGPT, ApiFormat.GEMINI -> m.unsigned()
    ApiFormat.OPENAI_CHAT -> if (bindsToPrefix(m.rawPayload)) m.unsigned() else m
    else -> m
}

/**
 * The reply [m] with what it said and thought left out. Its tool calls stay, so each still has its result after it, and
 * so do Anthropic's tool searches, which later calls refer to. [note] stands in its place where nothing else is left.
 */
fun leftOutReply(m: Message, note: String): Message {
    val calls = m.toolCalls.isNotEmpty()
    val kept = m.parts.filterNot { it is Part.Text || it is Part.Reasoning || it is Part.ReplyPictures }
    val reply = m.copy(parts = if (calls) kept else listOf(Part.Text(note)) + kept)
    return when {
        m.format == ApiFormat.ANTHROPIC_MESSAGES -> reply.copy(rawPayload = m.rawPayload?.let { silent(it, if (calls) null else note) })
        // A Chat Completions payload holds what the server wants back beside a call, never the text.
        m.format == ApiFormat.OPENAI_CHAT && calls -> withoutBoundReasoning(reply)
        else -> reply.unsigned()
    }
}

private fun Message.unsigned(): Message = if (rawPayload == null) this else copy(rawPayload = null)

/** An Anthropic turn's blocks [raw] without its text and thinking, with [note] as its text; null when they can't be read. */
private fun silent(raw: String, note: String?): String? {
    val blocks = runCatching { LlmJson.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return null
    val kept = blocks.filterNot { (it as? JsonObject)?.string("type") in SAID }
    val said = note?.let { buildJsonObject { put("type", TEXT); put(TEXT, it) } }
    return JsonArray(kept + listOfNotNull(said)).toString()
}
