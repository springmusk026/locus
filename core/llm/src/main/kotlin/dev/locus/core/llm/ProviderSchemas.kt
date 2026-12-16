package dev.locus.core.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Tool schemas cleaned for providers that take less than JSON Schema (docs/design/mcp-connectors.md,
 * "Schemas per provider"). MCP servers write `$ref`s into `$defs`/`definitions`, `["integer", "null"]` type
 * lists and `anyOf: [X, {"type": "null"}]` (Python's `Optional[int]`); a provider that rejects or drops those
 * turns a typed argument into an untyped one, or fails the request. A schema without them is returned
 * unchanged, byte for byte, so Locus's own tools and every chat's cached prefix stay as they were.
 *
 * - Gemini's OpenAI-compatible endpoint maps `parameters` onto Gemini's OpenAPI-style Schema
 *   (ai.google.dev/api/caching#Schema: one `type`, `nullable`, `anyOf`; no `$ref` or `$defs`). Refs are
 *   inlined, a type list with null becomes the type plus `nullable: true`, an `anyOf` of one type and null
 *   becomes that type plus `nullable: true`. `integer` stays `integer`.
 * - llama.cpp's grammar builder follows local refs but nested ones are unreliable (ggml-org/llama.cpp
 *   grammars/README.md, issue #8073): refs are inlined.
 * - Anthropic and OpenAI take JSON Schema as it is (non-strict); strict mode has its own rules ([StrictTools]).
 */
object ProviderSchemas {
    private const val MAX_DEPTH = 12
    private const val GEMINI_HOST = "generativelanguage.googleapis.com"

    /** [schema] as an OpenAI-compatible server at [host] should get it. */
    fun forHost(host: String?, schema: JsonObject): JsonObject = when (host) {
        GEMINI_HOST -> gemini(schema)
        else -> schema
    }

    /** For Gemini: refs inlined, null type lists and `Optional` unions turned into `nullable`. */
    fun gemini(schema: JsonObject): JsonObject = if (!anyNode(schema, GEMINI_CHANGES)) schema else rewrite(schema, schema, nullable = true, depth = 0, refs = emptySet()) as JsonObject

    /** For llama.cpp: refs inlined. */
    fun inlineRefs(schema: JsonObject): JsonObject = if (!anyNode(schema) { it.containsKey("\$ref") }) schema else rewrite(schema, schema, nullable = false, depth = 0, refs = emptySet()) as JsonObject

    /** What Gemini's schema has no room for: refs and definitions, null in a type list, a null branch. */
    private val GEMINI_CHANGES: (JsonObject) -> Boolean = { o ->
        o.containsKey("\$ref") || o.containsKey("\$defs") || o.containsKey("definitions") ||
            (o["type"] as? JsonArray)?.any { it.isNullType() } == true ||
            (o["anyOf"] as? JsonArray)?.any { (it as? JsonObject)?.isNullSchema() == true } == true
    }

    /** Whether [test] holds for any object anywhere in [e]. */
    private fun anyNode(e: JsonElement, test: (JsonObject) -> Boolean): Boolean = when (e) {
        is JsonObject -> test(e) || e.values.any { anyNode(it, test) }
        is JsonArray -> e.any { anyNode(it, test) }
        else -> false
    }

    private fun rewrite(e: JsonElement, root: JsonObject, nullable: Boolean, depth: Int, refs: Set<String>): JsonElement = when (e) {
        is JsonArray -> JsonArray(e.map { rewrite(it, root, nullable, depth + 1, refs) })
        is JsonObject -> rewriteObject(e, root, nullable, depth, refs)
        else -> e
    }

    private fun rewriteObject(e: JsonObject, root: JsonObject, nullable: Boolean, depth: Int, refs: Set<String>): JsonElement {
        val ref = (e["\$ref"] as? JsonPrimitive)?.contentOrNull
        // Too deep, or a ref back into itself or nowhere: an open object stands in, so the request stays valid.
        val target = ref?.takeIf { it !in refs }?.let { SchemaRefs.pointer(root, it) }
        return when {
            depth > MAX_DEPTH -> JsonObject(mapOf("type" to JsonPrimitive("object")))
            ref != null -> target?.let { t -> rewrite(JsonObject(t + e.filterKeys { it != "\$ref" }), root, nullable, depth + 1, refs + ref) }
                ?: JsonObject(e.filterKeys { it == "description" } + ("type" to JsonPrimitive("object")))
            else -> {
                val out = LinkedHashMap<String, JsonElement>()
                for ((key, value) in e) {
                    if (key != "\$defs" && key != "definitions") out[key] = child(key, value, root, nullable, depth, refs)
                }
                if (nullable) {
                    nullType(out)
                    nullBranch(out)
                }
                JsonObject(out)
            }
        }
    }

    private fun child(key: String, value: JsonElement, root: JsonObject, nullable: Boolean, depth: Int, refs: Set<String>): JsonElement = when (key) {
        // Property names and enum values are data, not schemas.
        "properties" -> (value as? JsonObject)?.let { p -> JsonObject(p.mapValues { rewrite(it.value, root, nullable, depth + 1, refs) }) } ?: value
        "enum", "const", "default", "examples", "required" -> value
        else -> rewrite(value, root, nullable, depth + 1, refs)
    }

    /** `type: [T, "null"]` → `type: T, nullable: true`. */
    private fun nullType(out: MutableMap<String, JsonElement>) {
        val types = out["type"] as? JsonArray ?: return
        val rest = types.filterNot { it.isNullType() }
        if (rest.size < types.size && rest.size == 1) {
            out["type"] = rest.single()
            out["nullable"] = JsonPrimitive(true)
        }
    }

    /** `anyOf: [X, {"type": "null"}]` → X's keys plus `nullable: true`; with more branches, just the null one goes. */
    private fun nullBranch(out: MutableMap<String, JsonElement>) {
        val branches = out["anyOf"] as? JsonArray ?: return
        val rest = branches.filterNot { (it as? JsonObject)?.isNullSchema() == true }
        val only = rest.singleOrNull() as? JsonObject
        when {
            rest.size == branches.size -> Unit
            only != null -> {
                out.remove("anyOf")
                out["nullable"] = JsonPrimitive(true)
                only.forEach { (k, v) -> out.putIfAbsent(k, v) }
            }
            else -> {
                out["anyOf"] = JsonArray(rest)
                out["nullable"] = JsonPrimitive(true)
            }
        }
    }

    private fun JsonElement.isNullType() = (this as? JsonPrimitive)?.contentOrNull == "null" && this !is JsonNull

    private fun JsonObject.isNullSchema() = (this["type"] as? JsonPrimitive)?.contentOrNull == "null" && size <= 2
}
