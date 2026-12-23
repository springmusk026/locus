package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Thinking blocks bound to another prefix (#782). On newer Claude models each thinking block's signature covers
 * everything before it: `system`, `tools` (a deferred tool once a search result referenced it) and the earlier
 * messages. When any of that differs from what the block was made with, the API refuses the request with a 400
 * `invalid_request_error`, "… Invalid `signature` in `thinking` block. The block is bound to a different
 * conversation. …" (prefix checks docs, platform.claude.com/docs/en/build-with-claude/preserved-thinking/prefix-checks,
 * read 2026-12-22). Only that sentence is matched; the rest of the message changes and can name tools or schemas.
 *
 * The adapter climbs one [Rung] per such refusal and never goes back down within a request: as it was, then with
 * `thinking.block_binding.prefix_mismatch_behavior: "drop_block"` and its beta (the API drops the blocks that don't
 * match), then with every thinking block left out (the setting didn't get through: a gateway stripped the header, or
 * answered "block_binding: Extra inputs are not permitted", or any 400 of its own to the first request with the
 * setting), then the error. The turn whose request recovered
 * carries a [Part.ThinkingDropped] marker, read from the request's messages alone, so later requests of the chat
 * start where it got to, and forks, restarts and helpers too. A chat without markers sends exactly what it did.
 */
internal object ThinkingBinding {
    const val BETA = "thinking-binding-controls-2026-08-01"

    private const val MISMATCH = "the block is bound to a different conversation"
    private const val SETTING_REFUSED = "block_binding: extra inputs are not permitted"

    /** What a request sends about bound thinking blocks, in the order a refused request climbs. */
    enum class Rung {
        /** As always. */
        NORMAL,

        /** With the drop-block setting and its beta. */
        SETTING,

        /** Without the thinking blocks an earlier by-hand recovery left out; the thinking since then is sent. */
        TRIMMED,

        /** Without any thinking block. */
        STRIPPED,
        ;

        /**
         * The rung after this one; null on the last, where a refusal is the error. The setting didn't get through
         * where a chat is [TRIMMED], so a new mismatch there goes to [STRIPPED] at once.
         */
        val next: Rung? get() = when (this) {
            NORMAL -> SETTING
            SETTING, TRIMMED -> STRIPPED
            STRIPPED -> null
        }
    }

    /**
     * Where a request on [model] starts: at the rung the last marker for [model] in [messages] recorded, else
     * [Rung.NORMAL]. Markers for other models don't count: the setting is per model, and a model that never needed it
     * sends what it always did.
     */
    fun start(messages: List<Message>, model: String): Rung = when (markers(messages).lastOrNull { it.value.model == model }?.value?.byHand) {
        null -> Rung.NORMAL
        false -> Rung.SETTING
        true -> Rung.TRIMMED
    }

    /**
     * The index before which the request leaves thinking blocks out: all of [messages] once this request itself
     * reached [Rung.STRIPPED]; else up to the turn of the last by-hand marker (any model), whose own thinking and
     * everything after it was made without those blocks and is valid; else none (0).
     */
    fun stripBefore(messages: List<Message>, rung: Rung): Int = when {
        rung == Rung.STRIPPED -> messages.size
        else -> markers(messages).lastOrNull { it.value.byHand }?.index ?: 0
    }

    /** Whether a 400's [body] is the refusal [Rung] is about, while the request was on [rung]. */
    fun refuses(body: String, rung: Rung): Boolean {
        val text = body.lowercase()
        return MISMATCH in text || (rung == Rung.SETTING && SETTING_REFUSED in text)
    }

    /** The marker for the turn a request on [rung] produced: null when it started there, so only recoveries are recorded. */
    fun marker(messages: List<Message>, model: String, rung: Rung): Part.ThinkingDropped? =
        if (rung == start(messages, model)) null else Part.ThinkingDropped(model, byHand = rung == Rung.STRIPPED)

    /**
     * Whether a request on [rung] with [messages] could be refused for bound thinking, so its 400 is read: an
     * Anthropic turn carries a signed thinking block or a redacted one, or the request sends the setting. Every other
     * 400 is thrown exactly as before.
     */
    fun mayRefuse(messages: List<Message>, rung: Rung): Boolean = rung == Rung.SETTING || messages.any { m ->
        val raw = m.rawPayload?.takeIf { m.role == Role.ASSISTANT && m.format == ApiFormat.ANTHROPIC_MESSAGES && "thinking" in it } ?: return@any false
        val blocks = runCatching { LlmJson.parseToJsonElement(raw) as? JsonArray }.getOrNull().orEmpty()
        blocks.any { b ->
            val o = b as? JsonObject
            o?.string("type") == "redacted_thinking" || (o?.string("type") == "thinking" && !o.string("signature").isNullOrEmpty())
        }
    }

    /**
     * The request's `thinking`: `{"type": "adaptive", "display": "summarized"}` where the model thinks by default
     * or the user picked a level ([shown]), so the user sees a summary of the thinking and the notes between tool calls instead of a long
     * pause; with `block_binding` added on [Rung.SETTING]. `type: adaptive` is needed for the setting; on these
     * models it changes nothing for a request that had no `thinking`. Null when neither applies.
     */
    fun thinking(shown: Boolean, rung: Rung): JsonObject? {
        val setting = rung == Rung.SETTING
        if (!shown && !setting) return null
        return buildJsonObject {
            put("type", "adaptive")
            if (shown) put("display", "summarized")
            if (setting) putJsonObject("block_binding") { put("prefix_mismatch_behavior", "drop_block") }
        }
    }

    private fun markers(messages: List<Message>): List<IndexedValue<Part.ThinkingDropped>> = messages.withIndex()
        .filter { it.value.role == Role.ASSISTANT }
        .flatMap { (i, m) -> m.parts.filterIsInstance<Part.ThinkingDropped>().map { IndexedValue(i, it) } }
}
