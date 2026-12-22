package dev.locus.core.llm

import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The `tools` of an Anthropic request ([AnthropicChatModel.buildBody]). */
internal object AnthropicTools {
    /**
     * [request]'s tools as the API takes them. With server-side tool [search], find_tools and call_tool are deferred
     * with the rest: the search tool replaces them, but a turn that used them (on another model) still names declared
     * tools. [strictModel]: strict tool use applies (Anthropic's own API and a model that has it, [StrictTools]).
     * [lastControl]: the frozen prefix's `cache_control` for the last tool loaded up front, when there's no system
     * prompt to carry it; never on a deferred tool, which can't carry one.
     */
    fun of(request: ChatRequest, search: Boolean, strictModel: Boolean, lastControl: JsonObject?): JsonArray {
        val (deferredHere, loaded) = if (search) request.tools.partition { it.name in DISCOVERY_TOOL_NAMES } else emptyList<ToolSpec>() to request.tools
        val sorted = loaded.sortedBy { it.name }
        val loadedNames = loaded.map { it.name }.toSet()
        // Every deferred tool's full definition goes in every request; the API keeps them out of
        // the cached prefix and expands only those a search returns (tool search tool docs).
        val deferred = if (!search) emptyList() else (deferredHere + request.deferredTools.filter { PORTABLE_TOOL_NAME.matches(it.name) })
            .distinctBy { it.name }.filter { it.name !in loadedNames }
        // A tool a past search returned is sent as it was first sent, if the chat recorded it (FrozenTools).
        val referenced = if (search) FrozenTools.referenced(request.messages) else emptySet()
        val frozen = FrozenTools.frozen(request.messages, referenced, loadedNames)
        val live = deferred.filter { it.name !in frozen }
        // A chat that went strict-off sends frozen tools without the flag, with the same schema.
        val strictFrozen = if ((request.tools + request.deferredTools).any { it.strict }) frozen.values.filter { it.strict } else emptyList()
        val strict = if (strictModel) StrictTools.anthropic(sorted, live, strictFrozen) else emptyMap()
        return buildJsonArray {
            if (search) add(buildJsonObject { put("type", AnthropicChatModel.TOOL_SEARCH_TYPE); put("name", AnthropicChatModel.TOOL_SEARCH_NAME) })
            // Sorted by name so the tool block (part of the cached, signed prefix) is stable.
            sorted.forEachIndexed { i, tool ->
                val definition = definition(tool, deferred = false, strict[tool.name])
                add(if (lastControl != null && i == sorted.lastIndex) JsonObject(definition + ("cache_control" to lastControl)) else definition)
            }
            if (search) {
                val names = deferred.map { it.name }.toSet() + loadedNames + frozen.keys
                // A tool a past search returned must still be defined (else a 400), even if it's gone since
                // (an MCP server removed) and the chat has no record of it: it gets a stub that says so.
                val gone = referenced.filter { it !in names }
                (live + frozen.values.map(FrozenTools::spec) + gone.map(::stub)).sortedBy { it.name }
                    .forEach { add(definition(it, deferred = true, strict[it.name])) }
            }
        }
    }

    /** [strictSchema]: the tool goes out with `strict: true` and this schema ([StrictTools.anthropic]); null sends it as it is. */
    private fun definition(tool: ToolSpec, deferred: Boolean, strictSchema: JsonObject?) = buildJsonObject {
        put("name", tool.name)
        put("description", tool.description)
        put("input_schema", strictSchema ?: tool.inputSchema)
        if (strictSchema != null) put("strict", true)
        put("eager_input_streaming", true)
        if (deferred) put("defer_loading", true)
    }

    private fun stub(name: String) = ToolSpec(
        name, "No longer available (its MCP server was removed or changed). Don't call it.",
        JsonObject(mapOf("type" to JsonPrimitive("object"))),
    )
}
