package dev.locus.core.llm

import dev.locus.core.model.FoundTool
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
     *
     * [frozen] are found tools sent from their records ([FrozenTools]): after the loaded tools, the strict ones take
     * their share of the limits and are always included with their recorded schema, since their definition must not
     * change; other deferred tools get what's left. A frozen tool that wasn't strict never becomes strict. Without
     * frozen tools the choice is what it always was.
     */
    fun anthropic(loaded: List<ToolSpec>, deferred: List<ToolSpec>, frozen: List<FoundTool> = emptyList()): Map<String, JsonObject> {
        val chosen = LinkedHashMap<String, JsonObject>()
        var optional = 0
        var unions = 0
        fun choose(tools: List<ToolSpec>) {
            for (tool in ordered(tools.filter { it.strict })) {
                val fit = StrictSchema.anthropic(tool.inputSchema)?.let { schema -> schema to StrictSchema.cost(schema) }
                    ?.takeIf { (_, cost) -> within(chosen.size, optional + cost.optional, unions + cost.unions) }
                if (fit != null) {
                    chosen[tool.name] = fit.first
                    optional += fit.second.optional
                    unions += fit.second.unions
                }
            }
        }
        choose(loaded)
        for (tool in frozen.filter { it.strict && it.name !in chosen }) {
            val cost = StrictSchema.cost(tool.inputSchema)
            chosen[tool.name] = tool.inputSchema
            optional += cost.optional
            unions += cost.unions
        }
        choose(deferred.filter { d -> frozen.none { it.name == d.name } })
        return chosen
    }

    private fun within(tools: Int, optional: Int, unions: Int): Boolean =
        tools < ANTHROPIC_MAX_TOOLS && optional <= ANTHROPIC_MAX_OPTIONAL && unions <= ANTHROPIC_MAX_UNIONS

    /**
     * The schema to send strict on OpenAI for [tool] with [model], or null to send it as before. Never for a
     * fine-tuned model (`ft:`): its strict mode doesn't take `pattern`, `format`, numeric or item-count limits
     * (structured-outputs guide, "Some type-specific keywords are not yet supported").
     */
    fun openAi(tool: ToolSpec, model: String): JsonObject? =
        if (tool.strict && !model.trim().startsWith("ft:")) StrictSchema.openAi(tool.inputSchema) else null

    private fun ordered(tools: List<ToolSpec>): List<ToolSpec> =
        tools.sortedWith(compareByDescending<ToolSpec> { StrictSchema.typed(it.inputSchema) }.thenBy { it.name })
}

/** The strict-mode checks and lossless changes per provider, for [StrictTools]. */
internal object StrictSchema {
    data class Cost(val optional: Int, val unions: Int)

    private const val MAX_DEPTH = 10

    private val ANTHROPIC_KEYS = setOf(
        "type", "description", "title", "properties", "required", "additionalProperties", "items", "enum", "const",
        "anyOf", "allOf", "\$ref", "\$defs", "definitions", "default", "format", "minItems", "pattern",
    )
    private val ANTHROPIC_FORMATS = setOf("date-time", "time", "date", "duration", "email", "hostname", "uri", "ipv4", "ipv6", "uuid")

    private val OPENAI_KEYS = setOf(
        "type", "description", "properties", "required", "additionalProperties", "items", "enum", "const", "anyOf",
        "\$ref", "\$defs", "definitions", "pattern", "format", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum",
        "multipleOf", "minItems", "maxItems", "minLength", "maxLength",
    )
    private val OPENAI_FORMATS = setOf("date-time", "time", "date", "duration", "email", "hostname", "ipv4", "ipv6", "uuid")

    /** [typing]: the keys that say what a property is; one of them is required on each (an untyped one is free-form). */
    private class Rules(val keys: Set<String>, val formats: Set<String>, val allRequired: Boolean, val anthropic: Boolean, val typing: Set<String>)

    private val ANTHROPIC = Rules(
        ANTHROPIC_KEYS, ANTHROPIC_FORMATS, allRequired = false, anthropic = true, typing = setOf("type", "anyOf", "allOf", "\$ref", "enum", "const"),
    )
    private val OPENAI = Rules(OPENAI_KEYS, OPENAI_FORMATS, allRequired = true, anthropic = false, typing = setOf("type", "anyOf", "\$ref"))

    /** Regex features outside Anthropic's supported subset: lookaround and backreferences. */
    private val UNSUPPORTED_REGEX = Regex("""\(\?<?[=!]|\\[1-9]|\\k<""")

    /** Values that are data, not schemas: never looked into. */
    private val DATA = setOf("enum", "const", "default", "required", "examples")

    fun anthropic(schema: JsonObject): JsonObject? = convert(StrictBounds.relax(schema) as JsonObject, ANTHROPIC)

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
            localOk(n, rules) && objectOk(n, rules) && children(n).all { it is JsonObject && eligible(it, root, rules, depth + 1, refs) }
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
        // allOf with two or more branches: Anthropic refuses it beside refs and unions, and closing each branch
        // (additionalProperties: false) would make an intersection of objects accept nothing.
        val allOfOk = ((n["allOf"] as? JsonArray)?.size ?: 0) <= 1
        val patternOk = (n["pattern"] as? JsonPrimitive)?.contentOrNull?.let { !UNSUPPORTED_REGEX.containsMatchIn(it) } ?: true
        // An array without items takes anything.
        val arrayOk = "array" !in SchemaRefs.types(n) || n["items"] is JsonObject
        return listOf(formatOk, itemsOk, enumOk, anyOfAlone, allOfOk, patternOk, arrayOk).all { it }
    }

    /**
     * An object closed to extra keys (or closable), with properties, each saying what it is, and all of them
     * required where the rules ask. One without properties is free-form: once closed it could only be `{}`. A tool
     * that takes no arguments isn't sent strict either: there's nothing to type, and each provider's no-argument
     * shape would be a guess.
     */
    private fun objectOk(n: JsonObject, rules: Rules): Boolean {
        if ("object" !in SchemaRefs.types(n)) return true
        val props = (n["properties"] as? JsonObject)?.takeIf { it.isNotEmpty() }
        val extra = n["additionalProperties"]
        val required = (n["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty().toSet()
        val extraOk = extra == null || (extra as? JsonPrimitive)?.booleanOrNull == false
        val typedOk = props?.values?.all { p -> p is JsonObject && rules.typing.any { it in p } } == true
        val requiredOk = !rules.allRequired || required.containsAll(props?.keys.orEmpty())
        return props != null && extraOk && typedOk && requiredOk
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

    /**
     * Optional parameters (not in `required`) and union-typed values (`anyOf`, or a type list), at every depth, as
     * the provider counts them: with refs inlined, so a definition used twice counts twice and one nobody uses
     * counts nothing, and through `allOf`.
     */
    fun cost(schema: JsonObject): Cost {
        var optional = 0
        var unions = 0
        fun walk(e: JsonElement?, depth: Int, refs: Set<String>) {
            val n = (e as? JsonObject)?.takeIf { depth <= MAX_DEPTH } ?: return
            val ref = (n["\$ref"] as? JsonPrimitive)?.contentOrNull
            if (ref != null) {
                if (ref !in refs) walk(SchemaRefs.pointer(schema, ref), depth + 1, refs + ref)
            } else {
                if (depth > 0 && (n["anyOf"] != null || n["type"] is JsonArray)) unions++
                (n["properties"] as? JsonObject)?.let { props ->
                    val required = (n["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty().toSet()
                    optional += props.keys.count { it !in required }
                    props.values.forEach { walk(it, depth + 1, refs) }
                }
                walk(n["items"], depth + 1, refs)
                listOf("anyOf", "allOf").forEach { k -> (n[k] as? JsonArray)?.forEach { walk(it, depth + 1, refs) } }
            }
        }
        walk(schema, 0, emptySet())
        return Cost(optional, unions)
    }

    /** Whether [schema] has an argument a model tends to quote: a number, a boolean, or a non-string enum. */
    fun typed(schema: JsonObject): Boolean = (schema["properties"] as? JsonObject)?.values?.any { p ->
        val o = p as? JsonObject ?: return@any false
        SchemaRefs.types(o).any { it == "integer" || it == "number" || it == "boolean" } ||
            (o["enum"] as? JsonArray)?.any { it is JsonPrimitive && it !is JsonNull && !it.isString } == true
    } == true
}
