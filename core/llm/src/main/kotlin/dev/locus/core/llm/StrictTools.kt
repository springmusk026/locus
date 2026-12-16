package dev.locus.core.llm

import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Provider strict tool mode (docs/design/mcp-connectors.md, "Argument types"): with `strict: true` the
 * provider's grammar makes the model's tool input match the schema, so `"2"` for an integer can't happen.
 * Only for chats created with it ([ToolSpec.strict], fixed per chat, so a chat's tool definitions never
 * change), only on the providers' own APIs, and only for tools whose schema already fits the provider's
 * documented strict subset, with lossless changes at most. Anything else is sent as before; Locus's own
 * coercion and checks still cover it.
 *
 * - Anthropic (platform.claude.com/docs/en/agents-and-tools/tool-use/strict-tool-use and
 *   build-with-claude/structured-outputs, "JSON schema limitations", read 2026-12-16): `strict: true` beside
 *   `input_schema`; `additionalProperties` must be `false` on objects; no `oneOf`, `not`, numeric or length
 *   constraints, `minItems` above 1, recursive or external `$ref`s, `anyOf` beside `type`/`properties`, complex
 *   enum values. Per request: at most 20 strict tools, 24 optional parameters and 16 union-typed parameters
 *   across them.
 * - OpenAI (developers.openai.com/api/docs/guides/function-calling and structured-outputs, read 2026-12-16):
 *   `strict: true` on the function; `additionalProperties: false` on every object and every property listed
 *   in `required`. Locus's tools mark optional arguments as optional, and turning them into required
 *   nullable ones would change what a call means, so only tools whose arguments are all required qualify.
 */
object StrictTools {
    const val ANTHROPIC_MAX_TOOLS = 20
    const val ANTHROPIC_MAX_OPTIONAL = 24
    const val ANTHROPIC_MAX_UNIONS = 16

    /** Anthropic models the strict tool use page lists (2026-12-16). */
    private val ANTHROPIC_MODEL_PREFIXES = listOf(
        "claude-fable-5", "claude-mythos-5", "claude-mythos-preview", "claude-opus-5", "claude-sonnet-5", "claude-haiku-5",
        "claude-opus-4-8", "claude-opus-4-7", "claude-opus-4-6", "claude-sonnet-4-6", "claude-opus-4-5", "claude-haiku-4-5",
    )

    fun anthropicModel(model: String): Boolean = ANTHROPIC_MODEL_PREFIXES.any { model.startsWith(it) }

    /**
     * The tools to send strict on Anthropic, by name, with the schema to send: [loaded] first (the chat's
     * declared tools, so their choice never depends on which MCP servers happen to be listed), then
     * [deferred]; tools with typed arguments (numbers, booleans, enums) before the rest, then by name; each
     * added only while the request stays within the per-request limits.
     */
    fun anthropic(loaded: List<ToolSpec>, deferred: List<ToolSpec>): Map<String, JsonObject> {
        val chosen = LinkedHashMap<String, JsonObject>()
        var optional = 0
        var unions = 0
        for (tool in ordered(loaded.filter { it.strict }) + ordered(deferred.filter { it.strict })) {
            val fit = StrictSchema.anthropic(tool.inputSchema)?.let { schema -> schema to StrictSchema.cost(schema) }
                ?.takeIf { (_, cost) -> within(chosen.size, optional + cost.optional, unions + cost.unions) }
            if (fit != null) {
                chosen[tool.name] = fit.first
                optional += fit.second.optional
                unions += fit.second.unions
            }
        }
        return chosen
    }

    private fun within(tools: Int, optional: Int, unions: Int): Boolean =
        tools < ANTHROPIC_MAX_TOOLS && optional <= ANTHROPIC_MAX_OPTIONAL && unions <= ANTHROPIC_MAX_UNIONS

    /** The schema to send strict on OpenAI for [tool], or null to send it as before. */
    fun openAi(tool: ToolSpec): JsonObject? = if (tool.strict) StrictSchema.openAi(tool.inputSchema) else null

    private fun ordered(tools: List<ToolSpec>): List<ToolSpec> =
        tools.sortedWith(compareByDescending<ToolSpec> { StrictSchema.typed(it.inputSchema) }.thenBy { it.name })
}

/** The strict-mode checks and lossless changes per provider, for [StrictTools]. */
internal object StrictSchema {
    data class Cost(val optional: Int, val unions: Int)

    private const val MAX_DEPTH = 10

    private val ANTHROPIC_KEYS = setOf(
        "type", "description", "title", "properties", "required", "additionalProperties", "items", "enum", "const",
        "anyOf", "allOf", "\$ref", "\$defs", "definitions", "default", "format", "minItems",
    )
    private val ANTHROPIC_FORMATS = setOf("date-time", "time", "date", "duration", "email", "hostname", "uri", "ipv4", "ipv6", "uuid")

    private val OPENAI_KEYS = setOf(
        "type", "description", "properties", "required", "additionalProperties", "items", "enum", "const", "anyOf",
        "\$ref", "\$defs", "definitions", "pattern", "format", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum",
        "multipleOf", "minItems", "maxItems",
    )
    private val OPENAI_FORMATS = setOf("date-time", "time", "date", "duration", "email", "hostname", "ipv4", "ipv6", "uuid")

    private class Rules(val keys: Set<String>, val formats: Set<String>, val allRequired: Boolean, val anthropic: Boolean)

    private val ANTHROPIC = Rules(ANTHROPIC_KEYS, ANTHROPIC_FORMATS, allRequired = false, anthropic = true)
    private val OPENAI = Rules(OPENAI_KEYS, OPENAI_FORMATS, allRequired = true, anthropic = false)

    /** Values that are data, not schemas: never looked into. */
    private val DATA = setOf("enum", "const", "default", "required", "examples")

    fun anthropic(schema: JsonObject): JsonObject? = convert(schema, ANTHROPIC)

    fun openAi(schema: JsonObject): JsonObject? = convert(schema, OPENAI)

    /** [schema] with `additionalProperties: false` on its objects, when it fits [rules]; null when it doesn't. */
    private fun convert(schema: JsonObject, rules: Rules): JsonObject? =
        if (SchemaRefs.types(schema) == listOf("object") && eligible(schema, schema, rules, 0, emptySet())) close(schema) as JsonObject else null

    private fun eligible(n: JsonObject, root: JsonObject, rules: Rules, depth: Int, refs: Set<String>): Boolean {
        if (depth > MAX_DEPTH || n.keys.any { it !in rules.keys }) return false
        val ref = (n["\$ref"] as? JsonPrimitive)?.contentOrNull
        return if (ref != null) {
            refOk(ref, n, root, rules, depth, refs)
        } else {
            localOk(n, rules) && objectOk(n, rules, depth) && children(n).all { it is JsonObject && eligible(it, root, rules, depth + 1, refs) }
        }
    }

    /** A local ref, alone in its object, that doesn't lead back into itself (recursion isn't allowed). */
    private fun refOk(ref: String, n: JsonObject, root: JsonObject, rules: Rules, depth: Int, refs: Set<String>): Boolean {
        val target = if (ref !in refs && n.size == 1) SchemaRefs.pointer(root, ref) else null
        return target != null && eligible(target, root, rules, depth + 1, refs + ref)
    }

    private fun localOk(n: JsonObject, rules: Rules): Boolean {
        val format = (n["format"] as? JsonPrimitive)?.contentOrNull
        val formatOk = format == null || format in rules.formats
        val itemsOk = !rules.anthropic || ((n["minItems"] as? JsonPrimitive)?.longOrNull ?: 0) <= 1
        val enumOk = (n["enum"] as? JsonArray)?.all { it is JsonPrimitive } ?: true
        val anyOfAlone = n["anyOf"] == null || (n["type"] == null && n["properties"] == null)
        return listOf(formatOk, itemsOk, enumOk, anyOfAlone).all { it }
    }

    /** An object closed to extra keys (or closable), with properties below the root, and all of them required where the rules ask. */
    private fun objectOk(n: JsonObject, rules: Rules, depth: Int): Boolean {
        if ("object" !in SchemaRefs.types(n)) return true
        val props = n["properties"] as? JsonObject
        val extra = n["additionalProperties"]
        val required = (n["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty().toSet()
        val extraOk = extra == null || (extra as? JsonPrimitive)?.booleanOrNull == false
        // A free-form object (no properties) could only ever be `{}` once additionalProperties is false.
        val propsOk = props != null || depth == 0
        val requiredOk = !rules.allRequired || props == null || required.containsAll(props.keys)
        return extraOk && propsOk && requiredOk
    }

    /** The schemas inside [n]: its properties, items, branches and definitions. */
    private fun children(n: JsonObject): List<JsonElement> = buildList {
        (n["properties"] as? JsonObject)?.values?.let(::addAll)
        n["items"]?.let(::add)
        listOf("anyOf", "allOf").forEach { k -> (n[k] as? JsonArray)?.let(::addAll) }
        listOf("\$defs", "definitions").forEach { k -> (n[k] as? JsonObject)?.values?.let(::addAll) }
        if (n["properties"] != null && n["properties"] !is JsonObject) add(JsonNull)
    }

    /** [e] with `additionalProperties: false` on every object schema that doesn't say. */
    private fun close(e: JsonElement): JsonElement = when (e) {
        is JsonArray -> JsonArray(e.map(::close))
        is JsonObject -> {
            val inner = e.mapValues { (k, v) ->
                when {
                    k == "properties" && v is JsonObject -> JsonObject(v.mapValues { close(it.value) })
                    k in DATA -> v
                    else -> close(v)
                }
            }
            JsonObject(if ("object" in SchemaRefs.types(e) && "additionalProperties" !in e) inner + ("additionalProperties" to JsonPrimitive(false)) else inner)
        }
        else -> e
    }

    /** Optional parameters (not in `required`) and union-typed ones (`anyOf`, or a type list), at every depth. */
    fun cost(schema: JsonObject): Cost {
        var optional = 0
        var unions = 0
        fun walk(e: JsonElement?, depth: Int) {
            val n = e as? JsonObject ?: return
            if (depth > MAX_DEPTH) return
            (n["properties"] as? JsonObject)?.let { props ->
                val required = (n["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty().toSet()
                optional += props.keys.count { it !in required }
                props.values.forEach { p ->
                    if (p is JsonObject && (p["anyOf"] != null || p["type"] is JsonArray)) unions++
                    walk(p, depth + 1)
                }
            }
            walk(n["items"], depth + 1)
            (n["anyOf"] as? JsonArray)?.forEach { walk(it, depth + 1) }
            listOf("\$defs", "definitions").forEach { k -> (n[k] as? JsonObject)?.values?.forEach { walk(it, depth + 1) } }
        }
        walk(schema, 0)
        return Cost(optional, unions)
    }

    /** Whether [schema] has an argument a model tends to quote: a number, a boolean, or a non-string enum. */
    fun typed(schema: JsonObject): Boolean = (schema["properties"] as? JsonObject)?.values?.any { p ->
        val o = p as? JsonObject ?: return@any false
        SchemaRefs.types(o).any { it == "integer" || it == "number" || it == "boolean" } ||
            (o["enum"] as? JsonArray)?.any { it is JsonPrimitive && it !is JsonNull && !it.isString } == true
    } == true
}
