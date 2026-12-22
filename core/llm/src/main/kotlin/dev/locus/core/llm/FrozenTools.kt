package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.FoundTool
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Deferred tools a tool search returned, kept as they were first sent (#782, docs/design/tool-discovery.md, "Found
 * tools stay as they were found"). A deferred tool (`defer_loading`) is part of what a thinking block's signature
 * covers once a `tool_search_tool_result` has referenced it, and from then on any change to its definition is a
 * change to the prefix ([ThinkingBinding]). An MCP server's tool list changes without the chat: the server goes
 * offline, is removed, or edits a description or schema. So the first request that sends a referenced tool records
 * it ([Part.FoundTools]) and every later request sends that record instead of today's definition.
 *
 * Read from the request's messages alone, like the other records, so forks, restarts and helpers send the same.
 */
internal object FrozenTools {
    /** Tools that past searches in [messages] returned (`tool_reference` blocks in replayed turns). */
    fun referenced(messages: List<Message>): Set<String> = buildSet {
        messages.forEach { m ->
            val raw = m.rawPayload?.takeIf { m.role == Role.ASSISTANT && m.format == ApiFormat.ANTHROPIC_MESSAGES && "tool_reference" in it } ?: return@forEach
            addAll(referencedIn(raw))
        }
    }

    /** Tools a turn's own blocks ([raw], its payload) returned from a search. */
    fun referencedIn(raw: String?): Set<String> {
        if (raw == null || "tool_reference" !in raw) return emptySet()
        val blocks = runCatching { LlmJson.parseToJsonElement(raw) as? JsonArray }.getOrNull().orEmpty()
        return blocks.flatMap { b ->
            val content = ((b as? JsonObject)?.takeIf { it.string("type") == "tool_search_tool_result" }?.get("content") as? JsonObject)
            (content?.get("tool_references") as? JsonArray).orEmpty().mapNotNull { r -> (r as? JsonObject)?.string("tool_name") }
        }.toSet()
    }

    /** Each recorded tool in [messages] by name, from its earliest record. */
    fun records(messages: List<Message>): Map<String, FoundTool> = buildMap {
        messages.filter { it.role == Role.ASSISTANT }.forEach { m ->
            m.parts.filterIsInstance<Part.FoundTools>().forEach { p -> p.tools.forEach { putIfAbsent(it.name, it) } }
        }
    }

    /**
     * The tools this request sends from their records: [referenced] ones with a record, whether their server is listed,
     * offline, changed or gone. A tool also loaded up front ([loaded]) is sent as it always was.
     */
    fun frozen(messages: List<Message>, referenced: Set<String>, loaded: Set<String>): Map<String, FoundTool> =
        records(messages).filterKeys { it in referenced && it !in loaded }

    /** [found] as the tool its record says, schema as sent; strict only where [StrictTools.anthropic] says so. */
    fun spec(found: FoundTool): ToolSpec = ToolSpec(found.name, found.description, found.inputSchema)

    /**
     * What the turn that [sent] produced records: each tool a search returned (in the history, or in the turn's own
     * blocks, [raw]) that has no record yet and whose real definition [body] carried as a deferred tool (not a stub for
     * one that's gone), exactly as it went: name, description, schema and whether it was strict. Null when none.
     */
    fun recorded(sent: ChatRequest, raw: String?, body: JsonObject): Part.FoundTools? {
        val tools = body["tools"] as? JsonArray
        val known = records(sent.messages).keys
        val wanted = (referenced(sent.messages) + referencedIn(raw)).filter { it !in known }.toSet()
        if (tools == null || wanted.isEmpty()) return null
        val real = (sent.tools + sent.deferredTools).map { it.name }.toSet()
        val found = tools.mapNotNull { it as? JsonObject }
            .filter { it["defer_loading"] == JsonPrimitive(true) && it.string("name").let { n -> n in wanted && n in real } }
            .mapNotNull { def ->
                val schema = def["input_schema"] as? JsonObject ?: return@mapNotNull null
                FoundTool(def.string("name").orEmpty(), def.string("description").orEmpty(), schema, strict = def["strict"] == JsonPrimitive(true))
            }
        return found.takeIf { it.isNotEmpty() }?.let(Part::FoundTools)
    }
}
