package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Role
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Anthropic content blocks as a reply keeps them and as later requests send them back. Pure functions over the
 * stored turns: the store is never changed, only what one request carries.
 */
internal object AnthropicHistory {
    private const val FALLBACK = "fallback"
    private val THINKING = setOf("thinking", "redacted_thinking")
    private val CALLS = setOf("tool_use", "server_tool_use")

    /**
     * Whether an Anthropic turn in [messages] has a `fallback` block. The API takes one in the history only with the
     * `server-side-fallback-2026-07-01` beta, also on a request without `fallbacks` (refusals and fallback docs,
     * platform.claude.com/docs/en/build-with-claude/refusals-and-fallback, read 2026-12-22), so a chat that once fell
     * back sends the beta on every later request, whatever the model.
     */
    fun hasFallback(messages: List<Message>): Boolean = messages.any { m ->
        blocks(m) { "\"$FALLBACK\"" in it }?.any { (it as? JsonObject)?.string("type") == FALLBACK } == true
    }

    /**
     * [messages] as one request sends them: the thinking and redacted thinking blocks of the Anthropic turns before
     * index [stripBefore] left out ([ThinkingBinding]), and every `fallback` block left out when [dropFallback] (a
     * host other than Anthropic's own API, where the block doesn't exist). The same list when nothing changes, so a
     * chat without either sends what it always did.
     */
    fun forWire(messages: List<Message>, stripBefore: Int, dropFallback: Boolean): List<Message> {
        if (stripBefore <= 0 && !dropFallback) return messages
        var changed = false
        val out = messages.mapIndexed { i, m ->
            val strip = i < stripBefore
            val blocks = blocks(m) { raw -> (strip && "thinking" in raw) || (dropFallback && "\"$FALLBACK\"" in raw) } ?: return@mapIndexed m
            val kept = blocks.filterNot { b ->
                val type = (b as? JsonObject)?.string("type")
                (strip && type in THINKING) || (dropFallback && type == FALLBACK)
            }
            if (kept.size == blocks.size) m else m.copy(rawPayload = JsonArray(kept).toString()).also { changed = true }
        }
        return if (changed) out else messages
    }

    /**
     * A finished reply's blocks ([closed]: whether each got its `content_block_stop`) as the turn keeps them.
     *
     * A reply that stopped for anything but `tool_use` (the output limit, a refusal) can leave a `tool_use` or
     * `server_tool_use` block open: it's half a call, so it's neither run nor sent back. Without a stop reason (some
     * gateways leave it out) the blocks are kept as they always were. After a mid-stream fallback,
     * the blocks before the last `fallback` block came from the declined attempt and go back as the refusals and
     * fallback docs say: text is kept, a `server_tool_use` is kept with its result block and dropped without one,
     * and `tool_use`, thinking, redacted thinking, `connector_text` and anything else (a `compaction` block) go.
     */
    fun replyBlocks(blocks: List<Pair<JsonObject, Boolean>>, stopReason: String?): List<JsonObject> {
        val early = stopReason != null && stopReason != "tool_use"
        val kept = blocks.filter { (block, closed) -> closed || !early || block.string("type") !in CALLS }.map { it.first }
        val boundary = kept.indexOfLast { it.string("type") == FALLBACK }
        if (boundary < 0) return kept
        val answered = kept.mapNotNull { it.string("tool_use_id") }.toSet()
        val servers = kept.take(boundary).filter { it.string("type") == "server_tool_use" }.mapNotNull { it.string("id") }.filter { it in answered }.toSet()
        return kept.filterIndexed { i, block -> i >= boundary || keptBeforeFallback(block, servers) }
    }

    private fun keptBeforeFallback(block: JsonObject, servers: Set<String>): Boolean = when (block.string("type")) {
        "text" -> true
        "server_tool_use" -> block.string("id") in servers
        // A server tool's result block (tool_search_tool_result, web_search_tool_result, …) names its call.
        else -> block.string("tool_use_id")?.let { it in servers } == true
    }

    /** [m]'s Anthropic blocks when it's an Anthropic assistant turn whose payload passes [worth] (a quick look first); null otherwise. */
    private fun blocks(m: Message, worth: (String) -> Boolean): JsonArray? {
        val raw = m.rawPayload?.takeIf { m.role == Role.ASSISTANT && m.format == ApiFormat.ANTHROPIC_MESSAGES && worth(it) } ?: return null
        return runCatching { LlmJson.parseToJsonElement(raw) as? JsonArray }.getOrNull()
    }
}
